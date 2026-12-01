"""Bake the actual runtime truck cabin geometry and review the fitted drive poses."""
import argparse
import hashlib
import json
import sys
from pathlib import Path
from zipfile import ZipFile

import bpy
from mathutils import Vector

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
from inspect_structure_quality import inspect
from production_materials import atlas_export
from render_city_street_demo import load_mesh_templates
from structure_art import box, render_export, reset

OUT = ROOT / "build/candidates/vehicle-cabins"
PRE = ROOT / "previews/city-sections/vehicle-cabins"
DUMP = ROOT / "build/test-visuals/vehicle-cabin-triangles.json"
KIT = ROOT / "assets/game/kenney/retro-urban-kit-2.0.zip"
SCALE = 1.9


def native(vertex):
    x, y, z = vertex
    return x, -z, y


def srgb_factor(color):
    def linear(n):
        f = n / 255
        return f / 12.92 if f <= .04045 else ((f + .055) / 1.055) ** 2.4
    return (*(linear((color >> shift) & 255) for shift in (16,8,0)), 1)


def material(rgb, texture=None, opacity=1):
    style = (rgb, texture, opacity)
    label = ("Glazing" if opacity < 1 else "Cab finish") + str(style)
    result = bpy.data.materials.get(label)
    if result:
        return result
    result = bpy.data.materials.new(label)
    result.use_nodes = True
    nodes = result.node_tree.nodes
    links = result.node_tree.links
    bsdf = nodes.get("Principled BSDF")
    color = srgb_factor(rgb)
    bsdf.inputs["Base Color"].default_value = color
    if texture:
        node = nodes.new("ShaderNodeTexImage")
        node.image = bpy.data.images.load(str(OUT / "Textures" / texture), check_existing=True)
        node.interpolation = "Closest"
        links.new(node.outputs["Color"], bsdf.inputs["Base Color"])
        bsdf.inputs["Roughness"].default_value = .78
    elif opacity < 1:
        result.surface_render_method = "BLENDED"
        bsdf.inputs["Alpha"].default_value = opacity
        bsdf.inputs["Roughness"].default_value = .17
    else:
        # Fabric-like upholstery and rubber, smoother powder-coated panels and
        # calm dash highlights each retain their own palette through the bake.
        coordinates = nodes.new("ShaderNodeTexCoord")
        noise = nodes.new("ShaderNodeTexNoise")
        noise.inputs["Scale"].default_value = 130 if rgb in (0x725e49,0x5c5651,0x242423) else 77
        noise.inputs["Detail"].default_value = 2
        links.new(coordinates.outputs["Object"], noise.inputs["Vector"])
        colors = nodes.new("ShaderNodeValToRGB").color_ramp
        colors.elements[0].position = .25
        colors.elements[0].color = (*(channel * .76 for channel in color[:3]),1)
        colors.elements[1].position = .8
        colors.elements[1].color = (*(min(1,channel * 1.15) for channel in color[:3]),1)
        ramp = next(node for node in nodes if node.type == "VALTORGB")
        links.new(noise.outputs["Fac"], ramp.inputs[0])
        links.new(ramp.outputs["Color"], bsdf.inputs["Base Color"])
        bsdf.inputs["Roughness"].default_value = .88 if rgb in (0x725e49,0x5c5651,0x242423) else .64
    return result


def mesh_from_dump(name, faces, location=(0,0,0), scale=1):
    vertices, indices, keys = [], [], {}
    for face in faces:
        tri = []
        for intermediate in face["vertices"]:
            xyz = native(intermediate)
            if xyz not in keys:
                keys[xyz] = len(vertices)
                vertices.append(xyz)
            tri.append(keys[xyz])
        indices.append(tri)
    mesh = bpy.data.meshes.new(name)
    mesh.from_pydata(vertices, [], indices)
    mesh.update()
    obj = bpy.data.objects.new(name, mesh)
    bpy.context.scene.collection.objects.link(obj)
    obj.location = location
    obj.scale = (scale,)*3
    uv = mesh.uv_layers.new(name="Source")
    colors = {}
    for polygon, face in zip(mesh.polygons, faces):
        texture = face["texture"]
        key = (face["srgb"] if not texture else 0xffffff, texture, face["opacity"])
        if key not in colors:
            colors[key] = len(mesh.materials)
            mesh.materials.append(material(*key))
        polygon.material_index = colors[key]
        for loop, coords in zip(polygon.loop_indices, face["uv"]):
            uv.data[loop].uv = (coords[0], 1 - coords[1])
    return obj


def save(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, indent=2)+"\n", encoding="utf-8")


def bake(cab):
    reset()
    ident = cab["asset"]
    mesh = mesh_from_dump(ident, cab["faces"])
    coords = [vertex.co for vertex in mesh.data.vertices]
    envelope = [[round(op(q[axis] for q in coords),6) for axis in range(3)] for op in (min,max)]
    root, _, _ = atlas_export(ident, OUT / ident, [],1024)
    record = {"id": ident, "path": root.relative_to(ROOT).as_posix(),
              "exterior": cab["exterior"], "role": "driver and passenger cabin",
              "category": "vehicle-cabin", "placement_kind": "snap-component",
              "native_source_scale": SCALE, "plot_id": "plot-5", "organic": False,
              "local_bounds_z_up": envelope, "isolated_atlas_cells": True}
    save(root.parent / "authored-contract.json", record)
    render_export(root, PRE / ident, resolution=(768,670), front_positive_y=True)
    return record


def context(data):
    if any(not any(0 < face["opacity"] < 1 for face in model["body"]) for model in data["cabins"]):
        raise ValueError("Runtime JSON has no separate glazing. Regenerate it with the current game build.")
    reset()
    scene = bpy.context.scene
    with ZipFile(KIT) as book:
        textures = sorted({face["texture"] for model in data["cabins"] for role in ("body","cargo")
                           for face in model[role] if face["texture"]})
        for name in textures:
            path = OUT / "Textures" / name
            path.parent.mkdir(exist_ok=True)
            path.write_bytes(book.read("Models/GLB format/Textures/" + name))
    for index, cab in enumerate(data["cabins"]):
        x = -1.42 if index == 0 else 1.42
        body = mesh_from_dump(cab["exterior"], cab["body"], (x,0,0), SCALE)
        body["cargo_loaded"] = bool(index)
        if index:
            mount = cab["cargoMount"]
            location = Vector((x,0,0)) + Vector(native(mount["offset"])) * SCALE
            mesh_from_dump(cab["exterior"]+"-cargo", cab["cargo"], location, SCALE*mount["scale"])
        export = OUT / cab["asset"] / (cab["asset"]+".glb")
        templates, _ = load_mesh_templates(scene, export)
        for i, (mesh, transform, _) in enumerate(templates):
            obj = bpy.data.objects.new(cab["asset"]+str(i), mesh)
            obj.matrix_world = transform
            obj.scale *= SCALE
            obj.location += Vector((x,0,0))
            scene.collection.objects.link(obj)
    box("Inset review apron", (0,1.6,-.04),(15,16,.08),material(0x535656),bevel=0)
    for y in (2.95,5.45,7.95):
        box("Lane centre stripe", (0,y,.002),(.08,1.39,.004),material(0xc5b88c),bevel=0)
    scene.world = bpy.data.worlds.new("Open daytime review")
    scene.world.use_nodes = True
    scene.world.node_tree.nodes["Background"].inputs[0].default_value = (.18,.23,.28,1)
    scene.world.node_tree.nodes["Background"].inputs[1].default_value = .75
    bpy.ops.object.light_add(type="AREA",location=(-2,2,6))
    light = bpy.context.object
    light.data.energy = 1800
    light.data.size = 5
    light.rotation_euler = (-light.location).to_track_quat("-Z","Y").to_euler()
    # Soft fill from the open rear of the review space makes controls
    # readable in the studio proof. Runtime screenshots use game lighting.
    for x in (-1.42,1.42):
        bpy.ops.object.light_add(type="POINT",location=(x, .63, 1.33))
        lamp = bpy.context.object
        lamp.data.energy = .13
        lamp.data.shadow_soft_size = .05
    bpy.ops.object.camera_add()
    camera = bpy.context.object
    camera.data.clip_start = .036
    scene.camera = camera
    scene.render.engine = "CYCLES"
    scene.cycles.samples = 8
    scene.cycles.use_denoising = True
    scene.render.resolution_x, scene.render.resolution_y = 1320, 860
    scene.render.resolution_percentage = 100
    scene.view_settings.view_transform = "AgX"
    bpy.context.preferences.filepaths.save_version = 0
    bpy.ops.file.pack_all()
    bpy.ops.wm.save_as_mainfile(filepath=str(OUT / "vehicle-cab-context.blend"))
    root = PRE / "drive-poses"
    root.mkdir(parents=True,exist_ok=True)
    eye = Vector(native(data["eye"])) * SCALE
    views = [
        ("unloaded-green-loaded-grey", (6.0,5.3,3.8), (0,0,.85), "ORTHO", 8.9),
        ("green-driver-seat", eye+Vector((-1.42,0,0)),
         eye+Vector((-1.42,5.0,-.47)), "PERSP", 18),
        ("loaded-grey-driver-seat", eye+Vector((1.42,0,0)),
         eye+Vector((1.42,5.0,-.47)), "PERSP", 18),
    ]
    for name, location, target, kind, field in views:
        camera.location = location
        camera.rotation_euler = (Vector(target)-camera.location).to_track_quat("-Z","Y").to_euler()
        camera.data.type = kind
        if kind == "ORTHO":
            camera.data.ortho_scale = field
        else:
            camera.data.lens = field
        scene.render.filepath = str(root/(name+".png"))
        bpy.ops.render.render(write_still=True)
    (OUT/"study.json").write_text(json.dumps(
        {"input_sha256": hashlib.sha256(DUMP.read_bytes()).hexdigest(),
         "driven_scale": SCALE, "purpose": "Staging study from actual game geometry, not the OpenGL client"},
        indent=2)+"\n",encoding="utf-8")


def main(args):
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--context-only", action="store_true")
    cli.add_argument("--asset-only", action="store_true")
    parsed = cli.parse_args(args)
    data = json.loads(DUMP.read_text(encoding="utf-8"))
    if not parsed.context_only:
        records = [bake(entry) for entry in data["cabins"]]
        save(ROOT/"data/vehicle-cabin-contracts.json", {entry["id"]:entry for entry in records})
        calibration = json.loads((ROOT/"reports/city-section-inspection.json").read_text(encoding="utf-8"))
        refs = [row for row in calibration if row["category"].startswith("reference-")]
        save(ROOT/"reports/vehicle-cabin-inspection.json", refs +
             [inspect({**row, "path":str(ROOT/row["path"])}) for row in records])
    if not parsed.asset_only:
        context(data)


if __name__ == "__main__":
    main(sys.argv[sys.argv.index("--")+1:] if "--" in sys.argv else [])
