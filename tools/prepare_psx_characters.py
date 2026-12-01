"""Bake the selected Characters PSX 1.2 assets for use by a local game checkout."""

import argparse
import hashlib
import json
import os
import sys
import tempfile
from math import pi
from pathlib import Path
from zipfile import ZipFile

import bpy
from mathutils import Matrix, Vector


ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "assets/private/quality-references/characters.zip"
OUTPUT = ROOT / "build/runtime-characters"
ARCHIVE_SHA = "f039d8daf0c839756c5da5d2b31d312c3c77d161cd2dcc764bc7fb057fb9a98c"
PREFIX = "Characters_psx_1.2/Characters_psx_02/"
CAST = {
    "psx-unraveled-warden": "Male/Character_17_Police.fbx",
    "psx-unraveled-medic": "Female/Character_23_Female_Doctor.fbx",
    "psx-unraveled-shade": "Male/Character_31.fbx",
    "psx-penitent-confessor": "Killer_M/Character_Killer_03.fbx",
    "psx-penitent-flagellant": "Killer_M/Character_Killer_06.fbx",
    "psx-penitent-votary": "Killer_M/Character_Killer_09.fbx",
    "psx-begotten-harrower": "Killer_M/Character_Monster_02.fbx",
    "psx-begotten-devourer": "Killer_M/Character_Monster_05.fbx",
    "psx-begotten-mourner": "Killer_M/Character_Monster_08.fbx",
    "psx-lost-wailer": "Killer_M/Character_Monster.fbx",
}


def digest(data):
    return hashlib.sha256(data).hexdigest()


def import_character(model_id, source_path, texture_path, destination):
    bpy.ops.wm.read_factory_settings(use_empty=True)
    bpy.ops.import_scene.fbx(filepath=str(source_path), use_image_search=False, use_anim=False)
    models = [obj for obj in bpy.context.scene.objects if obj.type == "MESH"]
    if len(models) != 1 or not models[0].data.uv_layers.active:
        raise ValueError(f"{model_id} needs one UV-mapped source mesh")
    model = models[0]
    positions = [model.matrix_world @ v.co for v in model.data.vertices]
    floor = min(v.z for v in positions)
    crown = max(v.z for v in positions)
    if not 1.4 < crown - floor < 2.9:
        raise ValueError(f"{model_id} is outside the verified source height range")
    foot = [v for v in positions if v.z < floor + 0.11]
    origin = Vector(((min(v.x for v in foot) + max(v.x for v in foot)) / 2,
                     (min(v.y for v in foot) + max(v.y for v in foot)) / 2, floor))
    # The source faces Blender +X. Export +Y as glTF -Z to match the game.
    turn = Matrix.Rotation(pi / 2, 4, "Z")
    model.data.transform(turn @ Matrix.Translation(-origin) @ model.matrix_world)
    model.parent = None
    model.matrix_world = Matrix.Identity(4)
    model.name = model_id

    image = bpy.data.images.load(str(texture_path), check_existing=False)
    image.name = texture_path.stem
    image.pack()
    material = bpy.data.materials.new(texture_path.stem)
    material.use_nodes = True
    nodes = material.node_tree.nodes
    base = nodes.get("Principled BSDF")
    base.inputs["Roughness"].default_value = 0.9
    atlas = nodes.new("ShaderNodeTexImage")
    atlas.image = image
    atlas.interpolation = "Closest"
    material.node_tree.links.new(atlas.outputs["Color"], base.inputs["Base Color"])
    model.data.materials.clear()
    model.data.materials.append(material)
    for polygon in model.data.polygons:
        polygon.material_index = 0

    model.select_set(True)
    bpy.context.view_layer.objects.active = model
    model.data.calc_loop_triangles()
    triangles = len(model.data.loop_triangles)
    bpy.ops.export_scene.gltf(filepath=str(destination), export_format="GLB",
                              use_selection=True, export_animations=False)
    return {
        "triangles": triangles,
        "height_m": round(crown - floor, 4),
        "atlas_pixels": list(image.size),
        "glb_sha256": digest(destination.read_bytes()),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--archive", type=Path, default=SOURCE)
    args = parser.parse_args(sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else [])
    source = args.archive.resolve()
    measured = digest(source.read_bytes())
    if measured != ARCHIVE_SHA:
        raise ValueError("Archive SHA-256 differs from the audited Characters PSX 1.2 source")
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    with (tempfile.TemporaryDirectory(prefix="psx-character-bake-", dir=OUTPUT.parent) as temp,
          ZipFile(source) as archive):
        work = Path(temp)
        rows = {}
        for model_id, filename in CAST.items():
            mesh_entry = PREFIX + "Models/No-Rig/" + filename
            texture_entry = PREFIX + "Textures/" + Path(filename).stem + ".png"
            mesh_data, texture_data = archive.read(mesh_entry), archive.read(texture_entry)
            mesh = work / Path(mesh_entry).name
            texture = work / Path(texture_entry).name
            mesh.write_bytes(mesh_data)
            texture.write_bytes(texture_data)
            rows[model_id] = import_character(model_id, mesh, texture, work / (model_id + ".glb"))
            rows[model_id].update(mesh=mesh_entry, texture=texture_entry,
                                  mesh_sha256=digest(mesh_data), texture_sha256=digest(texture_data))
        # Publish a complete local bake only after every selected source converted.
        OUTPUT.mkdir(parents=True, exist_ok=True)
        manifest = work / "manifest.json"
        manifest.write_text(json.dumps({"archive_sha256": measured, "models": rows},
                                       indent=2) + "\n", encoding="utf-8")
        for model_id in CAST:
            model = model_id + ".glb"
            os.replace(work / model, OUTPUT / model)
        os.replace(manifest, OUTPUT / manifest.name)
    print(f"Baked {len(rows)} exact source character models into {OUTPUT}")


if __name__ == "__main__":
    main()
