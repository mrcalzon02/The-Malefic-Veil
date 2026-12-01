"""Independently reimport the three bag exports and probe stance and apertures."""
import hashlib
import json
import sys
from pathlib import Path

import bpy
from mathutils import Vector

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
from inspect_city_section_kit import binary_geometry


def evaluate(part):
    bpy.ops.wm.read_factory_settings(use_empty=True)
    path = ROOT / part["path"]
    bpy.ops.import_scene.gltf(filepath=str(path), merge_vertices=True)
    bpy.context.view_layer.update()
    meshes = [obj for obj in bpy.context.scene.objects if obj.type == "MESH"]
    coords = [obj.matrix_world @ vertex.co for obj in meshes for vertex in obj.data.vertices]
    lower = min(v.z for v in coords)
    ground = [v for v in coords if abs(v.z) <= .001]
    failures = []
    if abs(lower) > .0001 or len(ground) < 32 or max(v.x for v in ground) - min(v.x for v in ground) < .22:
        failures.append("Bag lacks a broad floor contact ring")
    tree = binary_geometry(meshes)
    samples = []
    # Samples at shoulder height probe the shell; the torn mouth ought to let
    # these rays through to its interior rather than hit a sealed front film.
    for x in (-.046, 0, .046):
        for height in (.204, .226):
            result = tree.ray_cast(Vector((x, -.69, height)), Vector((0,1,0)), 1.5)[0]
            samples.append(None if result is None else round(result.y, 5))
    if part["variant"] == "split":
        if sum(hit is None or hit > -.055 for hit in samples) < 4:
            failures.append("The torn mouth is visually filled or closed by the front shell")
    elif any(hit is None or hit > -.08 for hit in samples):
        failures.append("Closed bag contains an unintended front opening")
    return {"id": part["id"], "asset_sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
            "ground_min_m": lower, "resting_vertices": len(ground), "front_hits_y_m": samples,
            "failures": failures}


def main():
    data = json.loads((ROOT / "data/city-garbage-bags.json").read_text(encoding="utf-8"))
    result = [evaluate(p) for p in data["parts"]]
    (ROOT / "reports/city-garbage-bag-fit.json").write_text(
        json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result))
    if any(row["failures"] for row in result):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
