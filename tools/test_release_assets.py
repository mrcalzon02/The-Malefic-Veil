"""Exercise the desktop asset lock through real source files and nested ZIPs."""

import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

from release_assets import AssetError, AssetLock, JAR_NAME, PACKAGED_LOCK, source_errors, stage, verify, verify_editor_kit


class ReleaseAssetsTest(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.home = Path(scratch.name)
        self.checkout = self.home / "checkout"
        self.shared = "arsenal/stock.glb"
        self.notice = "kenney/PROVENANCE.md"
        self.jar_only = "audio/sample.bin"
        self.bytes = b"glTF fixture asset\x00"
        self.notice_bytes = b"Allowed source\n"
        self.sample = b"embedded sample fixture"
        groups = [
            dict(id="shared", source_prefix="assets/game", loose_prefix="assets/game", jar_prefix="",
                 files={self.shared: self.sha(self.bytes)}),
            dict(id="notice", source_prefix="assets/game", loose_prefix="assets/game",
                 files={self.notice: self.sha(self.notice_bytes)}),
            dict(id="jar-only", source_prefix="resources", jar_prefix="",
                 files={self.jar_only: self.sha(self.sample)}),
        ]
        self.lock_file = self.home / "lock.json"
        self.lock_file.write_text(json.dumps(dict(schema_version=1, groups=groups)), encoding="utf-8")
        self.lock = AssetLock.read(self.lock_file)
        self.inputs = {
            "assets/game/" + self.shared: self.bytes,
            "assets/game/" + self.notice: b"Allowed source\r\n",
            "resources/" + self.jar_only: self.sample,
            "assets/game/arsenal-blockouts/local-only.blend": b"authoring fixture",
        }
        for name, payload in self.inputs.items():
            target = self.checkout / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(payload)

    @staticmethod
    def sha(data):
        return hashlib.sha256(data).hexdigest()

    def package(self, mutate_outer=None, mutate_jar=None):
        jar_entries = {
            self.shared: self.bytes,
            self.jar_only: self.sample,
            "portraits/index.csv": b"id,image\n",
        }
        if mutate_jar:
            mutate_jar(jar_entries)
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, "w") as jar:
            for name, payload in jar_entries.items():
                jar.writestr(name, payload)
        members = {
            "assets/game/" + self.shared: self.bytes,
            "assets/game/" + self.notice: self.notice_bytes,
            PACKAGED_LOCK: self.lock.raw,
            JAR_NAME: buffer.getvalue(),
        }
        if mutate_outer:
            mutate_outer(members)
        output = self.home / "package.zip"
        with zipfile.ZipFile(output, "w") as archive:
            for name, payload in members.items():
                archive.writestr(name, payload)
        return output

    def test_stage_uses_exact_allowlist_and_normalizes_windows_metadata(self):
        self.assertEqual([], source_errors(self.lock, self.checkout))
        package = self.home / "package"
        stage(self.lock, self.checkout, package)
        self.assertEqual(self.notice_bytes, (package / "assets/game" / self.notice).read_bytes())
        self.assertEqual(self.lock.raw, (package / PACKAGED_LOCK).read_bytes())
        self.assertFalse((package / "assets/game/arsenal-blockouts").exists())
        self.assertFalse((package / "assets/game" / self.jar_only).exists())
        with self.assertRaisesRegex(AssetError, "fresh assets/game"):
            stage(self.lock, self.checkout, package)

    def test_stage_failures_leave_no_partial_package(self):
        (self.checkout / "assets/game" / self.shared).write_bytes(b"swapped source")
        (self.checkout / "resources" / self.jar_only).unlink()
        package = self.home / "package"
        with self.assertRaisesRegex(AssetError, "SHA-256 mismatch in source: assets/game/arsenal"):
            stage(self.lock, self.checkout, package)
        self.assertFalse((package / "assets/game").exists())
        self.assertTrue(any("Missing source" in text for text in source_errors(self.lock, self.checkout)))

    def test_valid_nested_archive(self):
        self.assertEqual([], verify(self.lock, self.package()))

    def test_editor_kit_requires_matching_class_bytes_and_membership(self):
        project = "org/beckenburg/editor/EditorProject.class"
        history = "org/beckenburg/editor/EditorHistory.class"
        extra = "org/beckenburg/editor/Unexpected.class"
        kit = self.home / "kit.jar"
        game = self.home / "game.jar"
        with zipfile.ZipFile(kit, "w") as archive:
            archive.writestr(project, b"original project class")
            archive.writestr(history, b"original history class")
        with zipfile.ZipFile(game, "w") as archive:
            archive.writestr(project, b"original project class")
            archive.writestr(history, b"original history class")
            archive.writestr("veil/Main.class", b"game class")
        self.assertEqual(2, verify_editor_kit(kit, game))

        with zipfile.ZipFile(game, "w") as archive:
            archive.writestr(project, b"unexpected class bytes")
            archive.writestr(extra, b"unexpected class")
        with self.assertRaises(AssetError) as rejected:
            verify_editor_kit(kit, game)
        self.assertIn(f"SHA-256 mismatch in editor class: {project}", str(rejected.exception))
        self.assertIn(f"Missing editor class: {history}", str(rejected.exception))
        self.assertIn(f"Unlisted editor class: {extra}", str(rejected.exception))

    def test_rejects_missing_tampered_and_unlisted_assets_in_loose_and_jar(self):
        def outer(members):
            members.pop("assets/game/" + self.shared)
            members["assets/private/casting.fbx"] = b"local only"
            members[PACKAGED_LOCK] = b"untrusted manifest"

        def jar(members):
            members[self.shared] = b"swapped binary"
            members.pop(self.jar_only)
            members["arsenal/extra.glb"] = b"not locked"
            members["otherwise-unknown/city-candidate.glb"] = b"also not locked"

        errors = verify(self.lock, self.package(outer, jar))
        self.assertEqual(7, len(errors), errors)
        self.assertIn("Unlisted loose asset: assets/private/casting.fbx", errors)
        self.assertIn(f"SHA-256 mismatch in loose asset: {PACKAGED_LOCK}", errors)
        self.assertIn("Missing loose asset: assets/game/" + self.shared, errors)
        self.assertIn("Unlisted JAR asset: arsenal/extra.glb", errors)
        self.assertIn("Unlisted JAR asset: otherwise-unknown/city-candidate.glb", errors)
        self.assertIn("SHA-256 mismatch in JAR asset: " + self.shared, errors)
        self.assertIn("Missing JAR asset: " + self.jar_only, errors)

    def test_rejects_aliased_and_unsafe_archive_paths(self):
        with self.assertRaisesRegex(AssetError, "Duplicate archive path"):
            verify(self.lock, self.package(lambda entries:
                entries.update({"Assets/Game/" + self.shared: self.bytes})))
        with self.assertRaisesRegex(AssetError, "Unsafe path"):
            verify(self.lock, self.package(lambda entries:
                entries.update({"assets/game/../../standalone": self.bytes})))


if __name__ == "__main__":
    unittest.main()
