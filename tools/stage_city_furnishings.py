"""Stage a selected public-domain Beckenburg set with its upstream provenance."""
import argparse
import hashlib
import json
import re
import struct
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DESTINATION = ROOT / "build/candidates/city-associated-furnishings"

# Group by the authoring library, then map each prop to a thematic room and mount.
SELECTION = {
    "household": {
        "level_lived_shelf_worn": ("civic", "floor", "open shelving"),
        "level_lived_sideboard_worn": ("civic", "floor", "counter storage"),
        "level_lived_card_table_worn": ("civic", "floor", "small meeting table"),
        "level_light_bare_bulb_worn": ("civic", "ceiling", "hanging fixture"),
    },
    "industrial": {
        "level_workbench_worn": ("workshop", "floor", "work surface"),
        "level_radiator_worn": ("workshop", "floor", "perimeter heating fixture"),
        "level_electrical_bank_worn": ("workshop", "floor", "electrical cabinet"),
        "level_boiler_modern_worn": ("workshop", "floor", "heating plant"),
    },
}


def sha(payload):
    return hashlib.sha256(payload).hexdigest()


def gltf_json(payload):
    magic, version, total, length, kind = struct.unpack_from("<4s4I", payload)
    if magic != b"glTF" or version != 2 or total != len(payload) or kind != 0x4E4F534A:
        raise ValueError("Invalid source GLB")
    return json.loads(payload[20:20 + length])


def editor_bounds(bounds):
    low, high = bounds
    # glTF up is +Y; Blender's scene goes +Z up and -Z(glTF) forward.
    return [[low[0], -high[2], low[1]], [high[0], -low[2], high[1]]]


def collect(checkout):
    manifest = []
    payloads = {}
    for library, parts in SELECTION.items():
        source_directory = Path("assets/libraries") / library
        resolved = (checkout / source_directory).resolve()
        if not resolved.is_relative_to(checkout):
            raise ValueError(f"Library path outside the checkout: {library}")
        license_file = resolved / "LICENSE.txt"
        license_bytes = license_file.read_bytes()
        if b"CC0-1.0" not in license_bytes:
            raise ValueError(f"CC0 declaration missing from {library}")
        source_manifest = resolved / "manifest.json"
        manifest_bytes = source_manifest.read_bytes()
        catalog = json.loads(manifest_bytes)
        if catalog["license"] != "CC0-1.0":
            raise ValueError(f"Unexpected source license for {library}")
        entries = {entry["id"]: entry for entry in catalog["assets"]}
        payloads[f"{library}-LICENSE.txt"] = license_bytes
        for asset_id, (theme, mount, use) in parts.items():
            row = entries[asset_id]
            original = Path(row["files"]["models"])
            source_path = (checkout / original).resolve()
            if row["license"] != "CC0-1.0" or not source_path.is_relative_to(resolved / "models"):
                raise ValueError(f"Cannot establish library scope for {asset_id}")
            payload = source_path.read_bytes()
            if sha(payload) != row["sha256"] or len(payload) != row["bytes"]:
                raise ValueError(f"Source bytes differ from the Beckenburg release manifest: {asset_id}")
            gltf = gltf_json(payload)
            if any("uri" in entry for key in ("images", "buffers") for entry in gltf.get(key, [])):
                raise ValueError(f"External resources in {asset_id}")
            payloads[source_path.name] = payload
            manifest.append({
                "id": asset_id, "family": theme, "mount": mount, "placement_use": use,
                "license": "CC0-1.0", "source_library": library,
                "source_path": original.as_posix(), "source_sha256": row["sha256"],
                "source_manifest": (source_directory / "manifest.json").as_posix(),
                "source_manifest_sha256": sha(manifest_bytes),
                "source_license_sha256": sha(license_bytes),
                "local_bounds_z_up": editor_bounds(row["bounds"]),
                "scale": 1, "path": (DESTINATION / source_path.name).relative_to(ROOT).as_posix(),
            })
    return manifest, payloads


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("beckenburg_checkout", type=Path)
    args = parser.parse_args()
    checkout = args.beckenburg_checkout.resolve()
    revision = subprocess.check_output(["git", "-C", str(checkout), "rev-parse", "HEAD"],
                                       text=True).strip()
    if not re.fullmatch(r"[0-9a-f]{40}", revision):
        raise ValueError("Expected a pinned Beckenburg source revision")

    assets, payloads = collect(checkout)
    DESTINATION.mkdir(parents=True, exist_ok=True)
    for name, payload in payloads.items():
        target = DESTINATION / name
        if not target.exists() or target.read_bytes() != payload:
            target.write_bytes(payload)
    result = {"schema_version": 1, "source_project": "The Beckenburg Project",
              "source_commit": revision, "license": "CC0-1.0", "assets": assets}
    (ROOT / "data/city-associated-furnishings.json").write_text(
        json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(f"Staged {len(assets)} matched Beckenburg furnishings at original scale.")


if __name__ == "__main__":
    main()
