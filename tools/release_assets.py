"""Stage and verify the locked I0 runtime assets for desktop releases."""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import sys
import tempfile
import zipfile


ROOT = Path(__file__).resolve().parents[1]
LOCK_PATH = Path("data/release-assets.json")
PACKAGED_LOCK = "assets/game/release-assets.json"
JAR_NAME = "MaleficVeil.jar"
EDITOR_CLASS_PREFIX = "org/beckenburg/editor/"
JAR_LIMIT_BYTES = 200 * 1024 * 1024
TEXT_LIMIT_BYTES = 4 * 1024 * 1024
TEXT_SUFFIXES = {".csv", ".json", ".md", ".txt"}
MODEL_SUFFIXES = {".glb", ".gltf", ".obj", ".vmesh"}
CONTROLLED_JAR_PREFIXES = (
    "aircraft/", "arsenal/", "arsenal-refined-approved/", "beckenburg/",
    "crafting/", "ggbot/", "kenney/", "weather/", "audio/", "psx-ui/",
    "veil-original-art/",
)
PRIVATE_PATH_PARTS = {
    "private", "runtime-characters", "quality-references", "candidates",
    "arsenal-blockouts", "city-associated-kit", "city-street-kit",
}


class AssetError(ValueError):
    """A package or source file broke the checked-in asset contract."""


def checked_path(name: str) -> str:
    path = PurePosixPath(name)
    if (not path.parts or name != path.as_posix() or path.is_absolute() or
            ".." in path.parts or any(ch in name for ch in "\\:\0")):
        raise AssetError(f"Unsafe path: {name!r}")
    return name


def path_with_prefix(prefix: str, suffix: str) -> str:
    return checked_path(f"{prefix}/{suffix}" if prefix else suffix)


@dataclass(frozen=True)
class Asset:
    source: str
    sha256: str
    loose: str | None
    embedded: str | None


@dataclass(frozen=True)
class AssetLock:
    raw: bytes
    assets: tuple[Asset, ...]

    @property
    def loose(self) -> dict[str, str]:
        return {asset.loose: asset.sha256 for asset in self.assets if asset.loose is not None}

    @property
    def embedded(self) -> dict[str, str]:
        return {asset.embedded: asset.sha256 for asset in self.assets if asset.embedded is not None}

    @classmethod
    def read(cls, path: Path) -> AssetLock:
        raw = path.read_bytes().replace(b"\r\n", b"\n")
        document = json.loads(raw)
        if not isinstance(document, dict) or document.get("schema_version") != 1:
            raise AssetError("Unsupported release asset lock schema")
        groups = document.get("groups")
        if not isinstance(groups, list) or not groups:
            raise AssetError("Release asset lock has no groups")
        assets: list[Asset] = []
        for group in groups:
            source_root = group["source_prefix"]
            loose_root = group.get("loose_prefix")
            embedded_root = group.get("jar_prefix")
            if loose_root is None and embedded_root is None:
                raise AssetError(f"No release destination for {group['id']}")
            if not group["files"]:
                raise AssetError(f"No asset paths in {group['id']}")
            for file, checksum in group["files"].items():
                checked_path(file)
                if not isinstance(checksum, str) or not re.fullmatch(r"[0-9a-f]{64}", checksum):
                    raise AssetError(f"Invalid SHA-256 in {group['id']} for {file}")
                source = path_with_prefix(source_root, file)
                if protected(source):
                    raise AssetError(f"Private or authoring input in the release asset lock: {source}")
                loose = path_with_prefix(loose_root, file) if loose_root is not None else None
                if loose is not None and (not loose.startswith("assets/game/") or loose == PACKAGED_LOCK):
                    raise AssetError(f"Loose asset must be staged under assets/game: {loose}")
                embedded = path_with_prefix(embedded_root, file) if embedded_root is not None else None
                if embedded is not None and protected(embedded):
                    raise AssetError(f"Private or authoring JAR entry in the asset lock: {embedded}")
                assets.append(Asset(source, checksum, loose, embedded))
        for target in ("source", "loose", "embedded"):
            paths = [getattr(asset, target) for asset in assets]
            names = [path.casefold() for path in paths if path is not None]
            if len(set(names)) != len(names):
                raise AssetError(f"Duplicate {target} asset paths in release lock")
        return cls(raw, tuple(assets))


def protected(name: str) -> bool:
    path = PurePosixPath(name.casefold())
    return (any(part in PRIVATE_PATH_PARTS for part in path.parts)
            or path.suffix.startswith(".blend") or path.suffix == ".fbx")


def hash_file(path: Path) -> str:
    with path.open("rb") as source:
        return digest_stream(source, path.name)


def standardized_text(stream, name: str) -> bytes:
    raw = stream.read(TEXT_LIMIT_BYTES + 1)
    if len(raw) > TEXT_LIMIT_BYTES:
        raise AssetError(f"Asset metadata exceeds the text verification limit: {name}")
    return raw.replace(b"\r\n", b"\n")


def is_text(name: str) -> bool:
    return PurePosixPath(name).suffix.lower() in TEXT_SUFFIXES


def digest_stream(stream, name: str) -> str:
    if is_text(name):
        return hashlib.sha256(standardized_text(stream, name)).hexdigest()
    digest = hashlib.sha256()
    for block in iter(lambda: stream.read(1024 * 1024), b""):
        digest.update(block)
    return digest.hexdigest()


def source_errors(lock: AssetLock, checkout: Path) -> list[str]:
    errors = []
    resolved = checkout.resolve()
    for asset in lock.assets:
        path = checkout / asset.source
        if not path.is_file():
            errors.append(f"Missing source: {asset.source}")
        elif path.is_symlink() or not path.resolve().is_relative_to(resolved):
            errors.append(f"Source must be a file inside the checkout: {asset.source}")
        elif hash_file(path) != asset.sha256:
            errors.append(f"SHA-256 mismatch in source: {asset.source}")
    return errors


def stage(lock: AssetLock, checkout: Path, package: Path) -> None:
    errors = source_errors(lock, checkout)
    if errors:
        raise AssetError("\n".join(errors))
    parent = package / "assets"
    target = parent / "game"
    if package.is_symlink() or parent.is_symlink():
        raise AssetError(f"Package staging needs a real directory: {package}")
    if target.exists() or target.is_symlink():
        raise AssetError(f"Staging requires a fresh assets/game directory: {target}")
    # A failure while copying leaves no partially populated deliverable.
    parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".release-assets-", dir=parent) as scratch:
        staged = Path(scratch) / "game"
        staged.mkdir()
        for asset in lock.assets:
            if asset.loose is None:
                continue
            output = staged / PurePosixPath(asset.loose).relative_to("assets/game")
            output.parent.mkdir(parents=True, exist_ok=True)
            source = checkout / asset.source
            if is_text(asset.source):
                with source.open("rb") as stream:
                    output.write_bytes(standardized_text(stream, asset.source))
            else:
                shutil.copyfile(source, output)
            if hash_file(output) != asset.sha256:
                raise AssetError(f"Source changed during staging: {asset.source}")
        (staged / Path(PACKAGED_LOCK).name).write_bytes(lock.raw)
        staged.rename(target)


def zip_files(archive: zipfile.ZipFile) -> dict[str, zipfile.ZipInfo]:
    files = {}
    seen = set()
    for info in archive.infolist():
        canonical = checked_path(info.filename.removesuffix("/") if info.is_dir() else info.filename)
        key = canonical.casefold()
        if key in seen:
            raise AssetError(f"Duplicate archive path: {info.filename}")
        seen.add(key)
        if stat.S_ISLNK(info.external_attr >> 16):
            raise AssetError(f"Symlink in archive: {info.filename}")
        if not info.is_dir():
            files[canonical] = info
    return files


def check_digests(archive, members, pinned, label, errors) -> None:
    for member, wanted in sorted(pinned.items()):
        if member not in members:
            errors.append(f"Missing {label}: {member}")
            continue
        with archive.open(members[member]) as stream:
            if digest_stream(stream, member) != wanted:
                errors.append(f"SHA-256 mismatch in {label}: {member}")


def verify_editor_kit(kit_path: Path, game_path: Path) -> int:
    with zipfile.ZipFile(kit_path) as kit, zipfile.ZipFile(game_path) as game:
        expected = {
            name: hashlib.sha256(kit.read(member)).hexdigest()
            for name, member in zip_files(kit).items()
            if name.startswith(EDITOR_CLASS_PREFIX) and name.endswith(".class")
        }
        if not expected:
            raise AssetError(f"No Beckenburg editor classes in {kit_path}")
        packaged = {
            name: member for name, member in zip_files(game).items()
            if name.startswith(EDITOR_CLASS_PREFIX) and name.endswith(".class")
        }
        errors = [f"Unlisted editor class: {name}" for name in sorted(packaged.keys() - expected.keys())]
        check_digests(game, packaged, expected, "editor class", errors)
        if errors:
            raise AssetError("\n".join(errors))
        return len(expected)


def check_jar(lock: AssetLock, outer, jar_info, errors) -> None:
    if jar_info.file_size > JAR_LIMIT_BYTES:
        errors.append(f"{JAR_NAME} exceeds the asset verification limit")
        return
    with tempfile.SpooledTemporaryFile(max_size=8 * 1024 * 1024) as scratch:
        with outer.open(jar_info) as source:
            shutil.copyfileobj(source, scratch)
        scratch.seek(0)
        with zipfile.ZipFile(scratch) as jar:
            members = zip_files(jar)
            expected = lock.embedded
            for name in sorted(members):
                folded = name.casefold()
                suffix = PurePosixPath(folded).suffix
                controlled = (folded.startswith(CONTROLLED_JAR_PREFIXES)
                              or suffix in MODEL_SUFFIXES or suffix == ".zip")
                if protected(folded) or (controlled and name not in expected):
                    errors.append(f"Unlisted JAR asset: {name}")
            check_digests(jar, members, expected, "JAR asset", errors)


def verify(lock: AssetLock, package: Path) -> list[str]:
    errors = []
    with zipfile.ZipFile(package) as outer:
        members = zip_files(outer)
        expected = {**lock.loose, PACKAGED_LOCK: hashlib.sha256(lock.raw).hexdigest()}
        for name in sorted(members):
            folded = name.casefold()
            controlled = folded.startswith("assets/") or PurePosixPath(folded).suffix in MODEL_SUFFIXES
            if protected(folded) or (controlled and name not in expected):
                errors.append(f"Unlisted loose asset: {name}")
        check_digests(outer, members, expected, "loose asset", errors)
        if JAR_NAME not in members:
            errors.append(f"Missing {JAR_NAME}")
        else:
            check_jar(lock, outer, members[JAR_NAME], errors)
    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--checkout", type=Path, default=ROOT, help="source tree, defaults to this tool's project")
    parser.add_argument("--manifest", type=Path, help="alternate asset lock for historical release archives")
    command = parser.add_subparsers(dest="command", required=True)
    command.add_parser("sources", help="verify source inputs before building")
    prepare = command.add_parser("stage", help="copy only locked assets to a fresh package directory")
    prepare.add_argument("--package", required=True, type=Path)
    audit = command.add_parser("verify", help="verify all required asset bytes in each release ZIP")
    audit.add_argument("archives", nargs="+", type=Path)
    editor = command.add_parser("editor-kit", help="compare the shaded editor classes to the verified SDK JAR")
    editor.add_argument("sdk_jar", type=Path)
    editor.add_argument("game_jar", type=Path)
    args = parser.parse_args()
    try:
        if args.command == "editor-kit":
            classes = verify_editor_kit(args.sdk_jar, args.game_jar)
            print(f"PASS {args.game_jar}: {classes} byte-matched Beckenburg editor classes")
            return 0

        lock = AssetLock.read(args.manifest or (args.checkout / LOCK_PATH))
        if args.command == "sources":
            errors = source_errors(lock, args.checkout)
            if errors:
                raise AssetError("\n".join(errors))
            print(f"PASS release asset sources: {len(lock.assets)} pinned inputs")
        elif args.command == "stage":
            stage(lock, args.checkout, args.package)
            print(f"PASS staged {len(lock.loose)} locked loose assets and the asset manifest")
        else:
            for archive in args.archives:
                errors = verify(lock, archive)
                if errors:
                    raise AssetError(f"{archive}:\n" + "\n".join(errors))
                print(f"PASS {archive}: {len(lock.loose)} loose and {len(lock.embedded)} JAR assets")
    except (AssetError, OSError, zipfile.BadZipFile, KeyError, TypeError, json.JSONDecodeError) as exc:
        print(f"RELEASE ASSET CHECK FAILED: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
