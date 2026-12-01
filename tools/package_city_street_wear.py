"""Collect the final, technically passing street wear candidates for local review."""
import hashlib
import json
from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED

ROOT = Path(__file__).resolve().parents[1]
GROUPS = (
    ("ground-splats", "city-ground-splat-contracts.json", "city-ground-splats-gate.json"),
    ("garbage-bags", "city-garbage-bag-contracts.json", "city-garbage-bag-gate.json"),
    ("vehicle-wrecks", "city-vehicle-wreck-contracts.json", "city-vehicle-wreck-gate.json"),
)


def read(path):
    return json.loads((ROOT / path).read_text(encoding="utf-8"))


def main():
    package = ROOT / "build/deliverables/city-street-wear-review.zip"
    package.parent.mkdir(parents=True, exist_ok=True)
    files, records = {}, []
    for group, contract, gate in GROUPS:
        results = {entry["id"]:entry for entry in read("reports/" + gate)["results"]}
        for ident, part in read("data/" + contract).items():
            model = (ROOT / part["path"]).resolve()
            if not model.is_relative_to(ROOT / "build/candidates"):
                raise ValueError(f"Unexpected path for {ident}")
            receipt = results[ident]
            digest = hashlib.sha256(model.read_bytes()).hexdigest()
            if receipt["technical_failures"] or digest != receipt["sha256"]:
                raise ValueError(f"Model differs from the inspected export: {ident}")
            editor = model.with_name(f"{ident}-editable.blend")
            if not editor.is_file():
                editor = model.with_name(f"{ident}-source.blend")
            atlases = sorted(p for p in model.parent.glob(f"{ident}-*.png") if
                             p.name.endswith(("-albedo.png", "-roughness.png", "-normal.png")))
            folder = f"{group}/{ident}"
            for path in (model, editor, *atlases):
                if not path.is_file():
                    raise FileNotFoundError(path)
                files[f"{folder}/{path.name}"] = path
            row = {"id": ident, "sha256":digest, "review_state":receipt["status"],
                   "model": f"{folder}/{model.name}", "editable": f"{folder}/{editor.name}",
                   "bounds_z_up": part.get("local_bounds_z_up")}
            if isinstance(part.get("source"),dict):
                row["source_provenance"] = part["source"]
            records.append(row)
    files["REVIEW.md"] = ROOT / "reports/city-street-wear-review-2026-11-30.md"
    for image in ("street-overview.png", "curb-refuse.png"):
        files["preview/" + image] = ROOT / "previews/city-sections/street-wear-study" / image
    staged = package.with_suffix(".zip.tmp")
    with ZipFile(staged,"w",compression=ZIP_DEFLATED, compresslevel=5) as archive:
        for name, path in files.items():
            archive.write(path, name)
        archive.writestr("manifest.json", json.dumps({"state": "staged review", "assets": records},indent=2))
    with ZipFile(staged) as archive:
        if archive.testzip() is not None:
            raise ValueError("Package verification failed")
    staged.replace(package)
    print(f"{len(records)} verified model packages, {package.stat().st_size // 1024} KiB: {package}")


if __name__ == "__main__":
    main()
