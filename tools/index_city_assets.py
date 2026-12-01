"""Build and search the city asset inventory from measured and licensed sources."""
import argparse
import csv
import json
import re
import zipfile
from pathlib import Path

from stage_city_furnishings import gltf_json, sha

ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT / "data"
CATALOG = DATA / "city-asset-index.json"

TAGS = {
    "lighting": {"light", "lamp", "lamppost", "bulb", "lantern", "sconce"},
    "plants": {"tree", "plant", "shrub", "grass", "planter", "flower", "ivy"},
    "seating": {"chair", "bench", "seat", "stool", "sofa", "booth"},
    "storage": {"shelf", "cabinet", "locker", "counter", "sideboard", "pantry"},
    "dining": {"restaurant", "diner", "kitchen", "kitchenware", "cafe", "table", "food", "dining"},
    "architecture": {"wall", "floor", "roof", "door", "window", "stairs", "awning", "canopy",
                     "frame", "partition", "facade", "covered"},
    "street": {"road", "parking", "barrier", "lamp", "bin", "dumpster", "litter", "sign"},
    "service": {"workbench", "workshop", "pump", "fuel", "radiator", "boiler", "electrical"},
    "clutter": {"litter", "newspaper", "advertising", "letters", "bottle", "tin", "trash", "detritus"},
    "transport": {"truck", "car", "van", "vehicle", "rail"},
}

# Proposed game-side recipes and drops use real economy IDs. Runtime wiring is
# explicit: these authoring definitions do not activate features or credit items.
PROFILES = {
    "structure-brick": ("attach", None, {"FIELD_STONE": 5}, ["FIELD_STONE"]),
    "structure-steel": ("attach", None, {"METAL_STOCK": 4}, ["METAL_STOCK"]),
    "lamppost": ("inspect", None, {"METAL_STOCK": 2, "CONDUCTOR_WIRE": 1}, ["METAL_STOCK"]),
    "awning": ("cover", None, {"TIMBER": 2, "CLOTH_ROLL": 2}, ["CLOTH_ROLL"]),
    "fuel-stop": ("inspect-fuel-receptacle", "forecourt-stock", {"METAL_STOCK": 5, "MACHINE_PARTS": 1}, ["METAL_STOCK"]),
    "restaurant": ("inspect-frontage", None, {"METAL_STOCK": 1}, ["METAL_STOCK"]),
    "bench": ("sit", None, {"TIMBER": 3, "METAL_STOCK": 1}, ["TIMBER"]),
    "trash-bin": ("search", "bin-salvage", {"METAL_STOCK": 2}, ["METAL_STOCK"]),
    "planting": ("gather", "plant-cuttings", {}, ["FIBER"]),
    "advertising": ("search", "paper-salvage", {}, ["FIBER"]),
    "detritus": ("search", "bin-salvage", {}, ["FIBER", "METAL_STOCK"]),
    "civic-furnishing": ("search", "diner-supplies", {}, ["TIMBER"]),
    "workshop-furnishing": ("search", "workshop-supplies", {}, ["METAL_STOCK"]),
    "garbage-bag": ("search", "bin-salvage", {}, []),
    "vehicle-wreck": ("inspect-salvage", "workshop-supplies", {}, ["METAL_STOCK"]),
}
POOLS = {
    "forecourt-stock": [["FUEL_CAN", 1, 4], ["MACHINE_PARTS", 1, 1]],
    "bin-salvage": [["FIBER", 1, 4], ["METAL_STOCK", 1, 1]],
    "plant-cuttings": [["FIBER", 1, 3], ["MEDICINAL_HERBS", 1, 1]],
    "paper-salvage": [["FIBER", 1, 1]],
    "diner-supplies": [["RATIONS", 1, 2], ["CLEAN_WATER", 1, 3], ["FIBER", 1, 2]],
    "workshop-supplies": [["METAL_STOCK", 1, 3], ["MACHINE_PARTS", 1, 1], ["CLOTH_ROLL", 1, 1]],
}
STREET_ROLES = {
    "fuel-pump": "fuel-stop", "fuel-canopy": "structure-steel", "diner-sign": "restaurant",
    "striped-awning": "awning", "park-bin": "trash-bin", "advertising-pile": "advertising",
    "street-litter": "detritus",
}


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def save(path, doc):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(doc, indent=2) + "\n", encoding="utf-8")


def terms(name):
    tokens = set(re.findall("[a-z0-9]+", name.lower()))
    return sorted(tag for tag, words in TAGS.items() if words & tokens)


def role_for(model):
    word = model.lower()
    tokens = set(re.findall("[a-z0-9]+", word))
    if word.startswith("detail-light-"):
        return "lamppost"
    for bits, role in [
        ({"awning"}, "awning"), ({"bench"}, "bench"),
        ({"dumpster", "bin"}, "trash-bin"), ({"tree", "shrub", "plant"}, "planting"),
        ({"bottle", "tin", "debris", "planks"}, "detritus"),
        ({"letters", "advertising"}, "advertising"),
    ]:
        if tokens.intersection(bits):
            return role
    return None


def record(ident, source, relative, digest, license_id, bounds=None, **fields):
    return {"id": ident, "source": source, "source_path": relative, "sha256": digest,
            "license": license_id, "tags": terms(ident), "bounds": bounds,
            "profile": role_for(ident), **fields}


def kenney_models():
    archive = "assets/game/kenney/retro-urban-kit-2.0.zip"
    with zipfile.ZipFile(ROOT / archive) as source:
        if b"CC0" not in source.read("License.txt"):
            raise ValueError("Kenney archive does not contain its CC0 declaration")
        for name in sorted(source.namelist()):
            if not name.startswith("Models/GLB format/") or not name.endswith(".glb"):
                continue
            payload = source.read(name)
            gltf = gltf_json(payload)
            accessors = gltf["accessors"]
            positions = [accessors[p["attributes"]["POSITION"]] for m in gltf["meshes"]
                         for p in m["primitives"]]
            bounds = [[op(p[key][axis] for p in positions) for axis in range(3)]
                      for key, op in [("min", min), ("max", max)]]
            yield record(Path(name).stem, "Kenney", name, sha(payload), "CC0-1.0", bounds,
                         source_archive=archive, axis_units="glTF Y-up, native units")


def beckenburg_models(checkout):
    for folder in sorted((checkout / "assets/libraries").iterdir()):
        manifest = folder / "manifest.json"
        license_file = folder / "LICENSE.txt"
        if not manifest.is_file() or not license_file.is_file():
            continue
        book = load(manifest)
        if book.get("license") != "CC0-1.0" or b"CC0-1.0" not in license_file.read_bytes():
            continue
        for entry in book["assets"]:
            relative = entry["files"]["models"]
            path = (checkout / relative).resolve()
            if not path.is_relative_to(folder / "models") or entry["license"] != "CC0-1.0":
                raise ValueError(f"Invalid published source row {relative}")
            payload = path.read_bytes()
            if sha(payload) != entry["sha256"]:
                raise ValueError(f"Source changed from release {relative}")
            yield record(entry["id"], "Beckenburg", relative, entry["sha256"], "CC0-1.0",
                         entry["bounds"], library=book["id"], axis_units="glTF Y-up, metres",
                         source_manifest=manifest.relative_to(checkout).as_posix())


def authored_models():
    groups = (
        ("city-section-contracts.json", "assembly"),
        ("city-associated-contracts.json", "assembly"),
        ("city-street-contracts.json", "street"),
        ("city-ground-splat-contracts.json", "ground-overlay"),
        ("city-garbage-bag-contracts.json", "garbage-bag"),
        ("city-vehicle-wreck-contracts.json", "vehicle-wreck"),
        ("vehicle-cabin-contracts.json", "vehicle-cabin"),
    )
    for name, group in groups:
        for entry in load(DATA / name).values():
            ident = entry["id"]
            payload = (ROOT / entry["path"]).read_bytes()
            row = record(ident, "Malefic Veil", entry["path"], sha(payload), "project-authoring",
                         entry.get("local_bounds_z_up"), axis_units="Blender Z-up, metres",
                         mount=entry.get("mount", "typed snap anchors"),
                         build_scope="editor staging", anchor_families=sorted(
                             {a["family"] for a in entry.get("anchors", [])}),
                         role=entry.get("role", entry.get("assembly_mode")))
            if group == "street":
                row["profile"] = STREET_ROLES[entry["role"]]
                row["rotation"] = "free yaw"
            elif group == "ground-overlay":
                row.update(profile=None, role="ground decal", mount="horizontal overlay",
                           interaction="visual only", rotation="free yaw", collision=False,
                           label=entry["label"], dimensions_m=entry["dimensions_m"],
                           surface_filters=entry["surface_filters"], texture=entry["texture"],
                           texture_sha256=entry["texture_sha256"])
            elif group == "garbage-bag":
                row.update(profile="garbage-bag", interaction_state="proposed", rotation="free yaw")
            elif group == "vehicle-wreck":
                source = entry["source"]
                row.update(profile="vehicle-wreck", interaction_state="proposed", rotation="free yaw",
                           license="CC0-1.0 derivative", source_vehicle=source["runtime_source_id"],
                           source_creator=source["artist"], source_mesh_sha256=source["mesh_sha256"],
                           source_scale=source["source_scale"])
            elif group == "vehicle-cabin":
                row.update(profile=None, mount="stock truck cab", role="first-person truck interior",
                           runtime_state="built from the VehicleCabin geometry",
                           source_vehicle=entry["exterior"],
                           source_scale=entry["native_source_scale"])
            else:
                style = entry.get("theme", "")
                row["profile"] = "structure-steel" if "steel" in style or "section-b-" in ident else "structure-brick"
            yield row


def validate_economy():
    with (ROOT / "economy/items.csv").open(newline="", encoding="utf-8") as file:
        items = {row["item_id"] for row in csv.DictReader(file)}
    for action, pool, materials, drops in PROFILES.values():
        if pool is not None and pool not in POOLS or not (materials.keys() | set(drops)) <= items:
            raise ValueError(f"Unknown items or pool in {action}")
        if any(n <= 0 for n in materials.values()):
            raise ValueError(f"Invalid build cost in {action}")
    for pool, rows in POOLS.items():
        if any(item not in items or count < 1 or weight < 1 for item, count, weight in rows):
            raise ValueError(f"Invalid drop definition in {pool}")


def build(checkout, full_inventory):
    validate_economy()
    rows = [*kenney_models(), *beckenburg_models(checkout), *authored_models()]
    selected = {entry["id"]: entry for entry in load(DATA / "city-associated-furnishings.json")["assets"]}
    for row in rows:
        entry = selected.get(row["id"])
        if entry is not None and row["source"] == "Beckenburg" and entry["source_sha256"] == row["sha256"]:
            row["role"] = entry["placement_use"]
            row["mount"] = entry["mount"]
            row["profile"] = None if entry["mount"] == "ceiling" else f'{entry["family"]}-furnishing'
            row["staged_path"] = entry["path"]
    profiles = {name: {"interaction": action, "resource_pool": pool, "proposed_build_cost": cost,
                       "proposed_salvage_items": drops}
                for name, (action, pool, cost, drops) in PROFILES.items()}
    pools = {name: [{"item": item, "count": count, "weight": weight} for item, count, weight in drops]
             for name, drops in POOLS.items()}
    result = {"schema_version": 1, "usage": "Source and build catalog. Proposed profiles require game integration.",
              "profiles": profiles, "proposed_resource_pools": pools, "assets": rows}
    save(CATALOG, result)
    print(f"Indexed {len(rows)} selected or licensed city assets.")
    if full_inventory is not None:
        candidates = load(full_inventory)["model_files"]
        verified = {r["source_path"] for r in rows if r["source"] == "Beckenburg"}
        indexed = [record(r["id"], "Beckenburg", r["path"], r["sha256"],
                          "CC0-1.0" if r["path"] in verified else "review-required",
                          label=r["label"], source_stage=r["status"])
                   for r in candidates]
        save(ROOT / "build/city-source-catalog/all-beckenburg.json", {"assets": indexed})
        print(f"Indexed {len(indexed)} full-library entries for local sourcing.")


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--beckenburg", type=Path, help="Rebuild the verified inventory from this checkout")
    cli.add_argument("--full-inventory", type=Path, help="Also index a local complete inventory snapshot")
    cli.add_argument("--all-beckenburg", action="store_true", help="Search the full local sourcing catalog")
    cli.add_argument("--find", default="", help="Search names, sources, roles, tags and profiles")
    cli.add_argument("--limit", type=int, default=24)
    cli.add_argument("--details", action="store_true", help="Show source, mount, and interaction profile")
    args = cli.parse_args()
    if args.beckenburg:
        build(args.beckenburg.resolve(), args.full_inventory)
    if args.find:
        index = ROOT / "build/city-source-catalog/all-beckenburg.json" if args.all_beckenburg else CATALOG
        words = args.find.lower().split()
        results = []
        collection = load(index)
        for row in collection["assets"]:
            text = " ".join(str(row.get(k, "")).lower() for k in
                            ("id", "source", "role", "tags", "profile", "label", "library"))
            if all(word in text for word in words):
                results.append(row)
        print(f"{len(results)} matching assets")
        for row in results[:args.limit]:
            if args.details:
                profile = collection.get("profiles", {}).get(row.get("profile"))
                pool = collection.get("proposed_resource_pools", {}).get(
                    profile["resource_pool"]) if profile and profile.get("resource_pool") else None
                print(json.dumps({"asset": row, "proposed_profile": profile,
                                  "proposed_drop_pool": pool}, ensure_ascii=False))
                continue
            print(f'{row["id"]:<45} {row["source"]:<14} {row["license"]}')


if __name__ == "__main__":
    main()
