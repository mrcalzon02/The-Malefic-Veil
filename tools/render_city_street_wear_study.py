"""Render an original curb vignette from the actual staged street-wear GLBs."""
import hashlib
import json
import math
import sys
from pathlib import Path
from zipfile import ZipFile

import bpy
from mathutils import Matrix, Vector

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
from render_city_street_demo import lit_kenney_materials, load_mesh_templates

OUT = ROOT / "build/candidates/city-street-wear-study"
PRE = ROOT / "previews/city-sections/street-wear-study"
KIT = ROOT / "assets/game/kenney/retro-urban-kit-2.0.zip"


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def texture_path(book, basename):
    member = f"Models/GLB format/Textures/{basename}"
    target = OUT / "Textures" / basename
    target.parent.mkdir(exist_ok=True)
    target.write_bytes(book.read(member))
    return target


def ground_material(name, texture, tint):
    finish = bpy.data.materials.new(name)
    finish.use_nodes = True
    tree = finish.node_tree
    shader = tree.nodes.get("Principled BSDF")
    shader.inputs["Roughness"].default_value = .92
    tex = tree.nodes.new("ShaderNodeTexImage")
    tex.image = bpy.data.images.load(str(texture), check_existing=True)
    tex.interpolation = "Closest"
    mix = tree.nodes.new("ShaderNodeMixRGB")
    mix.blend_type = "MULTIPLY"
    mix.inputs[0].default_value = 1
    mix.inputs[2].default_value = (*tint, 1)
    tree.links.new(tex.outputs["Color"], mix.inputs[1])
    tree.links.new(mix.outputs["Color"], shader.inputs["Base Color"])
    return finish


def face(name, points, material, scale=1):
    m = bpy.data.meshes.new(name)
    m.from_pydata(points, [], [tuple(range(len(points)))])
    m.update()
    ob = bpy.data.objects.new(name, m)
    bpy.context.scene.collection.objects.link(ob)
    m.materials.append(material)
    uv = m.uv_layers.new()
    side = len(set(p[1] for p in points)) == 1
    for p in m.polygons:
        for index, v in zip(p.loop_indices, p.vertices):
            point = points[v]
            uv.data[index].uv = (point[0] * scale, point[2 if side else 1] * scale)
    return ob


def quad(name, x0, x1, y0, y1, z, material, scale):
    return face(name, [(x0,y0,z), (x1,y0,z), (x1,y1,z), (x0,y1,z)], material, scale)


def component(family, ident):
    return ROOT / "build/candidates" / family / ident / f"{ident}.glb"


def placement(name, path, xyz, yaw, scale=1):
    scene = bpy.context.scene
    templates, _ = load_mesh_templates(scene, path)
    matrix = Matrix.Translation(Vector(xyz)) @ Matrix.Rotation(math.radians(yaw),4,"Z") @ Matrix.Scale(scale,4)
    for index, (data, transform, _) in enumerate(templates):
        obj = bpy.data.objects.new(f"{name}.{index}", data)
        scene.collection.objects.link(obj)
        obj.matrix_world = matrix @ transform
    return {"name": name, "path": path.relative_to(ROOT).as_posix(), "sha256": digest(path),
            "location_z_up": xyz, "yaw_degrees": yaw, "scale": scale}


def assemble_street(no_wrecks):
    with ZipFile(KIT) as book:
        for member in book.namelist():
            if member.startswith('Models/GLB format/Textures/') and member.endswith('.png'):
                texture_path(book, Path(member).name)
        asphalt = ground_material("Worn asphalt", texture_path(book, "asphalt.png"), (.81,.81,.79))
        paving_texture = texture_path(book, "concrete.png")
        slabs = [ground_material(f"Paving batch {i}", paving_texture, (t,t,t*.92))
                 for i, t in enumerate((.72,.77,.81))]
        kerb = ground_material("Kerb", paving_texture, (.56,.57,.56))
        source = OUT / "detail-dumpster-closed.glb"
        original_bin = book.read("Models/GLB format/detail-dumpster-closed.glb")
        source.write_bytes(lit_kenney_materials(original_bin))

    quad("Road", -4.75,4.75,-4.1,1.0,0,asphalt,.95)
    for y in range(3):
        for x in range(9):
            min_x, min_y = x-4.5, 1+y
            quad(f"Walk slab {x} {y}",min_x,min_x+1,min_y,min_y+1,.105,
                 slabs[(x+3*y+x*y)%len(slabs)],1.22)
    face("Raised curb edge", [(-4.5,1,0),(4.5,1,0),(4.5,1,.105),(-4.5,1,.105)],kerb,1.2)

    parts = [
        ("Service bin", source, (2.90,2.81,.105), 8, 2.0),
        ("Main sack", component("city-garbage-bags", "city-garbage-bag-upright"), (2.04,1.75,.105), -10, 1),
        ("Settled sack", component("city-garbage-bags", "city-garbage-bag-slumped"), (2.69,1.53,.105), 151, 1),
        ("Spilled sack", component("city-garbage-bags", "city-garbage-bag-split"), (3.42,1.61,.105), -12, 1),
        ("Road grit", component("city-ground-splats", "ground-splat-gravel"), (1.86,.24,0), 8, 1),
        ("Kerb debris", component("city-ground-splats", "ground-splat-rubble"), (-2.42,.34,0), -37, 1),
        ("Windblown wrappers", component("city-ground-splats", "ground-splat-trash"), (3.08,.20,0), -19, 1),
        ("Soil wash", component("city-ground-splats", "ground-splat-dirt"), (-2.89,2.07,.105), 23, 1),
        ("Dry leaves", component("city-ground-splats", "ground-splat-leaves"), (-1.28,1.56,.105), 170, 1),
        ("Oil on asphalt", component("city-ground-splats", "ground-splat-oil-tire"), (-.49,-.46,0), 49, 1),
    ]
    if not no_wrecks:
        parts.extend([
            ("Burned passenger car", component("city-vehicle-wrecks", "city-wreck-ggbot-01-car-burnt"),
             (-2.16,-1.45,0), 79, 1),
            ("Burned delivery truck", component("city-vehicle-wrecks", "city-wreck-kenney-truck-green-burnt"),
             (1.51,-1.60,0), 110, 1.9/1.05),  # Compare with the drivable truck size.
        ])
    return [placement(*entry) for entry in parts]


def main():
    no_wrecks = "--no-wrecks" in sys.argv
    preview = OUT / "proof" if no_wrecks else PRE
    OUT.mkdir(parents=True, exist_ok=True)
    preview.mkdir(parents=True, exist_ok=True)
    bpy.ops.wm.read_factory_settings(use_empty=True)
    scene = bpy.context.scene
    parts = assemble_street(no_wrecks)
    bpy.context.view_layer.update()
    bounds = [obj.matrix_world @ Vector(corner) for obj in scene.objects if obj.type == "MESH"
              for corner in obj.bound_box]
    if any(abs(v.x) > 5 or abs(v.y) > 5 or v.z < -.0001 or v.z > 10 for v in bounds):
        raise ValueError("Study exceeds plot-10")
    scene.world = bpy.data.worlds.new("Overcast street")
    scene.world.use_nodes = True
    scene.world.node_tree.nodes["Background"].inputs[0].default_value = (.24,.27,.30,1)
    scene.world.node_tree.nodes["Background"].inputs[1].default_value = .67
    bpy.ops.object.light_add(type="AREA", location=(-2,-4,8))
    key = bpy.context.object
    key.data.energy = 2160
    key.data.shape = "DISK"
    key.data.size = 6
    key.rotation_euler = (-key.location).to_track_quat("-Z","Y").to_euler()
    bpy.ops.object.camera_add()
    camera = bpy.context.object
    scene.camera = camera
    scene.render.engine = "CYCLES"
    scene.cycles.samples = 16
    scene.cycles.use_denoising = True
    scene.render.resolution_x, scene.render.resolution_y = 1400, 915
    scene.render.resolution_percentage = 100
    scene.view_settings.view_transform = "AgX"
    bpy.context.preferences.filepaths.save_version = 0
    bpy.ops.file.pack_all()
    if not no_wrecks:
        bpy.ops.wm.save_as_mainfile(filepath=str(OUT / "city-street-wear-study.blend"))
    views = [
        ("street-overview", (9,-13,10.5), (0,.05,.15), "ORTHO", 12.9),
        ("curb-refuse", (4.65,-1.5,1.65), (2.52,1.3,.29), "PERSP", 40),
    ]
    evidence = {}
    for ident, position, look, camera_type, field in views:
        camera.location = position
        target = Vector(look)
        camera.rotation_euler = (target - camera.location).to_track_quat("-Z","Y").to_euler()
        camera.data.type = camera_type
        if camera_type == "ORTHO":
            camera.data.ortho_scale = field
        else:
            camera.data.lens = field
        image = preview / (ident + ".png")
        scene.render.filepath = str(image)
        bpy.ops.render.render(write_still=True)
        evidence[ident] = {"path": image.relative_to(ROOT).as_posix(), "sha256": digest(image)}
    if not no_wrecks:
        (OUT / "study-evidence.json").write_text(json.dumps(
            {"plot_id": "plot-10", "use": "staged visual study of exact exported candidates",
             "source_kit_sha256": digest(KIT), "parts": parts, "renders": evidence}, indent=2
        ) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
