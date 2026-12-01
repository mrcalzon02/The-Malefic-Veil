"""Stage static burnt variants of the city's original CC0 vehicle bodies."""
import argparse
from collections import defaultdict
from dataclasses import dataclass
import hashlib
import json
from pathlib import Path
import random
import struct
import sys
from zipfile import ZipFile

import bpy
import numpy as np
from mathutils import Vector
from mathutils.bvhtree import BVHTree

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
from build_city_section_kit import remove_degenerate_faces
from inspect_structure_quality import inspect
from production_materials import atlas_export
from structure_art import box, render_export, reset

WRECKS = ROOT / "build/candidates/city-vehicle-wrecks"
PREVIEWS = ROOT / "previews/city-sections/vehicle-wrecks"
REFERENCE_INSPECTION = ROOT / "reports/city-section-inspection.json"
KENNEY = ROOT / "assets/game/kenney/retro-urban-kit-2.0.zip"
GGBOT = ROOT / "assets/game/ggbot/psx-style-cars.zip"
GGBOT_HASH = "db67b0b0fbaa02454a5d000dc9ec1cc53f360e8f41ab44f3fb1c7e8f71e699e4"
KENNEY_HASH = "19201cbcb0d90080dfc33b54f5b4be2089de927c2a23274180798e7166d6b6ca"


@dataclass(frozen=True)
class Vehicle:
    source_id: str
    family: str
    member: str
    atlas: str
    dressing_scale: float
    # These exact source faces include glazing painted onto the solid mesh.
    glass_faces: tuple
    heat_origin_m: tuple
    heat_radius_m: float
    seed: int

    @property
    def asset_id(self):
        prefix = "kenney-" if self.family == "Kenney" else ""
        return f"city-wreck-{prefix}{self.source_id}-burnt"


VEHICLES = (
    Vehicle("ggbot-01-car", "GGBot", "Car 01/Car.obj", "Car 01/car.png", .52,
            (0, 1, 2, 5, 13, 17, 39, 40, 72, 94, 95, 96, 99, 107, 111, 133, 134, 166),
            (-.32, -.74, .71), .91, 62),
    Vehicle("truck-green", "Kenney", "Models/GLB format/truck-green.glb",
            "Models/GLB format/Textures/truck_alien.png", 1.05, (32, 33),
            (.14, .56, .73), .74, 105),
    Vehicle("ggbot-02-car2", "GGBot", "Car 02/Car2.obj", "Car 02/car2.png", .52,
            (15, 16, 17, 21, 22, 23, 74, 75, 76, 80, 81, 82),
            (.24, .55, .78), 1.01, 97),
    Vehicle("truck-grey", "Kenney", "Models/GLB format/truck-grey.glb",
            "Models/GLB format/Textures/truck.png", 1.05, (32, 33),
            (-.20, -.18, .67), .84, 174),
)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def save_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8")


def checked_archive(path, expected):
    actual = digest(path.read_bytes())
    if actual != expected:
        raise ValueError(f"Unexpected CC0 archive checksum for {path.name}: {actual}")
    return ZipFile(path)


def coords(x, height, depth):
    # Same axes as the engine's stock mesh, expressed in Blender Z-up.
    return Vector((x, -depth, height))


def from_obj(data):
    vertices, uvs, faces = [], [], []
    for line in data.decode("utf-8").splitlines():
        fields = line.split()
        if not fields:
            continue
        if fields[0] == "v":
            vertices.append(coords(*map(float, fields[1:4])))
        elif fields[0] == "vt":
            uvs.append(tuple(map(float, fields[1:3])))
        elif fields[0] == "f":
            face = []
            for corner in fields[1:]:
                v, uv = map(int, corner.split("/")[:2])
                face.append((v - 1, uvs[uv - 1]))
            faces.append(face)
    return vertices, faces


def from_glb(data):
    length, tag = struct.unpack_from("<II", data, 12)
    if data[:4] != b"glTF" or tag != 0x4E4F534A:
        raise ValueError("Unsupported source glTF")
    gltf = json.loads(data[20:20 + length])
    buf = data[28 + length:]

    def fetch(i):
        acc = gltf["accessors"][i]
        view = gltf["bufferViews"][acc["bufferView"]]
        f = {5121: "B", 5123: "H", 5125: "I", 5126: "f"}[acc["componentType"]]
        fmt = "<" + f * {"VEC3": 3, "VEC2": 2, "SCALAR": 1}[acc["type"]]
        start = view.get("byteOffset", 0) + acc.get("byteOffset", 0)
        stride = view.get("byteStride", struct.calcsize(fmt))
        return [struct.unpack_from(fmt, buf, start + j * stride) for j in range(acc["count"])]

    if len(gltf["meshes"]) != 1 or len(gltf["meshes"][0]["primitives"]) != 1:
        raise ValueError("Expected exact source truck topology")
    shape = gltf["meshes"][0]["primitives"][0]
    attr = shape["attributes"]
    verts = [coords(*v) for v in fetch(attr["POSITION"])]
    uv = [(u, 1 - v) for u, v in fetch(attr["TEXCOORD_0"])]
    indices = [n[0] for n in fetch(shape["indices"])]
    return verts, [[(j, uv[j]) for j in indices[i:i+3]] for i in range(0, len(indices), 3)]


def bounds(points):
    return [[fn(p[a] for p in points) for a in range(3)] for fn in (min, max)]


def surface(name, vertices, faces, mat, source_uv=False):
    mesh = bpy.data.meshes.new(name)
    mesh.from_pydata(vertices, [], [[j for j, _ in poly] for poly in faces])
    mesh.update()
    if source_uv:
        # Use the same first UV name on every mesh so Blender's join cannot
        # restore the source channel as the active Smart UV target.
        mesh.uv_layers.new(name="WreckBakeUV", do_init=False)
        uvs = mesh.uv_layers.new(name="LockedSourceUV")
        for poly, corners in zip(mesh.polygons, faces):
            for loop, (_, uv) in zip(poly.loop_indices, corners):
                uvs.data[loop].uv = uv
    obj = bpy.data.objects.new(name, mesh)
    bpy.context.collection.objects.link(obj)
    obj.data.materials.append(mat)
    return obj


def shader(name, cold, hot, rough=(.72, .96), source=None, spec=None):
    material = bpy.data.materials.new(name)
    material.use_nodes = True
    nodes = material.node_tree.nodes
    links = material.node_tree.links
    bsdf = nodes.get("Principled BSDF")
    pos = nodes.new("ShaderNodeNewGeometry").outputs["Position"]

    def scalar(operation, a, b):
        node = nodes.new("ShaderNodeMath")
        node.operation = operation
        for i, value in enumerate((a, b)):
            if isinstance(value, (int, float)):
                node.inputs[i].default_value = value
            else:
                links.new(value, node.inputs[i])
        return node.outputs[0]

    def mapping(value, start, end, low=0., high=1.):
        node = nodes.new("ShaderNodeMapRange")
        node.clamp = True
        node.interpolation_type = "SMOOTHSTEP"
        links.new(value, node.inputs["Value"])
        for socket, n in zip(("From Min", "From Max", "To Min", "To Max"), (start, end, low, high)):
            node.inputs[socket].default_value = n
        return node.outputs["Result"]

    def noise(scale, detail):
        node = nodes.new("ShaderNodeTexNoise")
        node.inputs["Scale"].default_value = scale
        node.inputs["Detail"].default_value = detail
        links.new(pos, node.inputs["Vector"])
        return node.outputs["Fac"]

    def color(value, a, b):
        node = nodes.new("ShaderNodeMixRGB")
        links.new(value, node.inputs[0])
        for i, shade in enumerate((a, b), 1):
            if isinstance(shade, tuple):
                node.inputs[i].default_value = (*shade, 1)
            else:
                links.new(shade, node.inputs[i])
        return node.outputs[0]

    macro = noise(8.5, 3)
    chips = noise(57., 2)
    grains = noise(135., 2)
    metal = color(mapping(grains, .29, .73), cold, hot)
    sat = metal
    if source is not None:
        uv = nodes.new("ShaderNodeUVMap")
        uv.uv_map = "LockedSourceUV"
        image = nodes.new("ShaderNodeTexImage")
        image.image = source
        image.interpolation = "Closest"
        image.extension = "REPEAT"
        links.new(uv.outputs["UV"], image.inputs["Vector"])
        desat = nodes.new("ShaderNodeHueSaturation")
        desat.inputs["Saturation"].default_value = .71
        desat.inputs["Value"].default_value = .81
        links.new(image.outputs["Color"], desat.inputs["Color"])
        dist = nodes.new("ShaderNodeVectorMath")
        dist.operation = "DISTANCE"
        links.new(pos, dist.inputs[0])
        dist.inputs[1].default_value = spec.heat_origin_m
        heat = scalar("ADD", dist.outputs["Value"], scalar("MULTIPLY", macro, .38))
        burnt = mapping(heat, .26, spec.heat_radius_m, 1., 0.)
        plume = nodes.new("ShaderNodeVectorMath")
        plume.operation = "DISTANCE"
        links.new(pos, plume.inputs[0])
        x, y, z = spec.heat_origin_m
        plume.inputs[1].default_value = (x * .48, y * .66, z + .40)
        cloud = scalar("ADD", plume.outputs["Value"], scalar("MULTIPLY", macro, .26))
        burnt = scalar("MAXIMUM", burnt, mapping(cloud, .15, spec.heat_radius_m * .78, .92, 0.))
        oxide = color(mapping(chips, .4, .67), (.045,.023,.015), (.225,.079,.030))
        rim = scalar("MULTIPLY", mapping(burnt, .11, .45), mapping(burnt, .57, .91, 1., 0.))
        worn = color(scalar("ADD", .055, scalar("MULTIPLY", rim, .77)), desat.outputs[0], oxide)
        sat = color(scalar("MULTIPLY", burnt, mapping(chips, .37, .70, .69, 1)), worn, metal)
    links.new(sat, bsdf.inputs["Base Color"])
    links.new(mapping(macro, .25, .77, *rough), bsdf.inputs["Roughness"])
    return material


def make_assets(image, spec):
    return {
        "hull": shader("Panel paint, localized oxidation and ash", (.014,.012,.011), (.078,.069,.054),
                       source=image, spec=spec),
        "edge": shader("Heat-cracked glass and oxide edges", (.041,.067,.061), (.137,.166,.130), (.5,.77)),
        "interior": shader("Ash-lined floor and hollow cabin", (.019,.016,.013), (.060,.049,.039)),
        "frames": shader("Blistered seat frame steel", (.089,.055,.032), (.23,.117,.061), (.7,.91)),
        "upholstery": shader("Collapsed seat foam", (.027,.019,.013), (.103,.066,.034)),
        "tires": shader("Blistered black tire belts", (.012,.011,.010), (.058,.051,.039)),
    }


def crack_rims(vertices, source_faces, selected, spec, material):
    """Apertures with torn or broken glass tongues connected to their actual edges."""
    ranges = defaultdict(list)
    for face_index in selected:
        ids = [j for j, _ in source_faces[face_index]]
        center = sum((vertices[j] for j in ids), Vector()) / len(ids)
        for j, k in zip(ids, ids[1:] + ids[:1]):
            a, b = vertices[j], vertices[k]
            key = tuple(sorted(tuple(round(v, 5) for v in p) for p in (a, b)))
            ranges[key].append((a, b, center))

    rng = random.Random(spec.seed)
    points, faces = [], []
    for entries in ranges.values():
        if len(entries) != 1:
            continue
        a, b, centroid = entries[0]
        count = 2 if (b - a).length > .30 else 1
        for k in range(count):
            left = a.lerp(b, k / count)
            right = a.lerp(b, (k + 1) / count)
            apex = left.lerp(right, rng.uniform(.25, .70)).lerp(centroid, rng.uniform(.13, .55))
            offset = len(points)
            points.extend((left, right, apex))
            faces.append([(offset + j, None) for j in range(3)])
    surface("Retained glazing fragments", points, faces, material)


def clip_height(vertices, polygon, z, keep_above):
    """Preserve original UVs across a height cut through painted hatch panels."""
    result = []
    for before, after in zip(polygon[-1:] + polygon[:-1], polygon):
        a, b = vertices[before[0]], vertices[after[0]]
        a_in, b_in = (a.z >= z) == keep_above, (b.z >= z) == keep_above
        if a_in != b_in:
            t = (z - a.z) / (b.z - a.z)
            i = len(vertices)
            vertices.append(a.lerp(b, t))
            uv = tuple(x + (y - x) * t for x, y in zip(before[1], after[1]))
            result.append((i, uv))
        if b_in:
            result.append(after)
    return result


def tube(name, points, material, radius=.013):
    data = bpy.data.curves.new(name, "CURVE")
    data.dimensions = "3D"
    data.bevel_depth = radius
    data.bevel_resolution = 1
    data.use_fill_caps = True
    spline = data.splines.new("POLY")
    spline.points.add(len(points) - 1)
    for p, loc in zip(spline.points, points):
        p.co = (*loc, 1)
    obj = bpy.data.objects.new(name, data)
    bpy.context.collection.objects.link(obj)
    obj.data.materials.append(material)
    bpy.ops.object.select_all(action="DESELECT")
    obj.select_set(True)
    bpy.context.view_layer.objects.active = obj
    bpy.ops.object.convert(target="MESH")


def interior(spec, mats):
    car = spec.family == "GGBot"
    x = .46 if car else .37
    low = .40 if car else .30
    mid = .18 if car else .47
    cabin_length = 1.65 if car else .56
    box("Burnt cabin footwell", (0, mid, low), (x * 2, cabin_length, .065), mats["interior"], bevel=.023)
    seat_side = x * .56
    dash_y = -.70 if car else .75
    dash_z = low + (.22 if car else .24)
    box("Collapsed dashboard", (0, dash_y, dash_z), (x * 1.97, .14, .105), mats["upholstery"],
        rot=(.12, 0, -.054), bevel=.019)
    seat_y = -.04 if car else .46
    seat_back = seat_y + (.13 if car else -.12)
    for pivot_x in (-seat_side, seat_side):
        box("Collapsed seat cushion", (pivot_x, seat_y, low + .09),
            (.31 if car else .21, .21, .09), mats["upholstery"], bevel=.025)
        for d in (-.10, .10):
            a = pivot_x + d
            tube("Seat frame rail", [(a, seat_y - .09, low + .032),
                (a, seat_back, low + .09), (a, seat_back + (.08 if car else -.03), dash_z + .14)],
                mats["frames"])
        tube("Exposed seat back",
             [(pivot_x - .10, seat_back, low + .09),
              (pivot_x - .10, seat_back + (.08 if car else -.03), dash_z + .14),
              (pivot_x + .08, seat_back + (.08 if car else -.03), dash_z + .13)],
             mats["frames"], .013)
    if car:
        box("Rear bench remains", (0, .67, low + .10), (x * 1.82, .31, .14),
            mats["upholstery"], rot=(.18, 0, .03), bevel=.022)


def car_pillars(spec, mats):
    """The stock sheets paint pillars into the glass UV. Retain their load paths."""
    wagon = spec.source_id == "ggbot-01-car"
    spans = ([
        ("A", (.589,-.765,.723), (.493,-.424,1.104)),
        ("B", (.574,-.085,.735), (.482,-.085,1.116)),
        ("C", (.559,.491,.733), (.477,.486,1.125)),
        ("D", (.529,1.338,.737), (.466,1.091,1.103)),
    ] if wagon else [
        ("A", (.621,-.685,.794), (.499,-.178,1.122)),
        ("B", (.614,.188,.816), (.502,.185,1.124)),
        ("C", (.621,1.228,.850), (.499,.860,1.126)),
    ])
    for sign in (-1, 1):
        for name, foot, top in spans:
            a = Vector((foot[0] * sign, foot[1], foot[2]))
            b = Vector((top[0] * sign, top[1], top[2]))
            # Keep both contacts seated in the stock beltline and roof sheet.
            a.z -= .023
            b.z += .003
            bend = a.lerp(b, .44)
            bend.x -= sign * (.010 if name == "B" else .003)
            tube(f"Oxidized {name} pillar", [a, bend, b], mats["frames"], .014)


def make_shell(spec, vertices, faces, opening, materials):
    retained = [face for i, face in enumerate(faces) if i not in opening]
    removed = [faces[i] for i in sorted(opening)]
    if spec.source_id == "ggbot-01-car":
        # Source hatch panes share two large painted body panels. Preserve the
        # lower tailgate panel and open the whole region above the window sill.
        split_faces = {1, 2, 95, 96}
        removed = [faces[i] for i in sorted(opening - split_faces)]
        for i in sorted(split_faces):
            retained.append(clip_height(vertices, faces[i], .733, False))
            removed.append(clip_height(vertices, faces[i], .733, True))
    shell = surface("Original shell and wheels with missing glass", vertices, retained,
                    materials["hull"], True)
    if spec.family == "GGBot":
        shell.data.materials.append(materials["tires"])
        for poly in shell.data.polygons:
            if abs(poly.center.x) > .405 and poly.center.z < .42:
                # The standalone source wheels have a cylindrical footprint,
                # whereas the outer paint panels continue above the wheel well.
                y = poly.center.y
                if abs(y - 1.03) < .33 or abs(y + 1.03) < .33:
                    poly.material_index = 1
        car_pillars(spec, materials)
    crack_rims(vertices, removed, range(len(removed)), spec, materials["edge"])


def read_vehicle(spec, ggbot):
    pack_path = ggbot if spec.family == "GGBot" else KENNEY
    expected = GGBOT_HASH if spec.family == "GGBot" else KENNEY_HASH
    with checked_archive(pack_path, expected) as pack:
        mesh = pack.read(spec.member)
        texture = pack.read(spec.atlas)
    vertices, faces = from_obj(mesh) if spec.family == "GGBot" else from_glb(mesh)
    floor_offset = -min(v.z for v in vertices) * spec.dressing_scale
    for v in vertices:
        v *= spec.dressing_scale
        v.z += floor_offset
    provenance = {
        "artist": "GGBotNet" if spec.family == "GGBot" else "Kenney",
        "license": "CC0-1.0", "archive_sha256": expected,
        "mesh_member": spec.member, "mesh_sha256": digest(mesh),
        "atlas_member": spec.atlas, "atlas_sha256": digest(texture),
        "runtime_source_id": spec.source_id,
        "source_scale": spec.dressing_scale, "source_ground_translation_z_m": floor_offset,
        "export_placement_scale": 1.0,
    }
    return vertices, faces, texture, provenance


def image_pixels(image):
    pixels = np.empty(len(image.pixels), np.float32)
    image.pixels.foreach_get(pixels)
    return pixels.reshape((image.size[1], image.size[0], 4))


def repaint_native_panels(mesh_objects, source, spec, out):
    """Transfer exact source atlas landmarks into the new bake, with local heat wear.

    The Cycles color bake may sample the wrong UV channel on triangles whose
    native UVs wrap across zero. Use explicit loop-corner interpolation for the
    source shell. The added metal, window edges and interior keep their bake.
    """
    baseline = bpy.data.images[spec.asset_id + "-albedo"]
    albedo = image_pixels(baseline)
    original = image_pixels(source)
    height, width = albedo.shape[:2]
    h_source, w_source = original.shape[:2]
    filled = np.zeros((height, width), dtype=bool)
    heat_source = np.array(spec.heat_origin_m, np.float32)
    plume_source = heat_source * [.48, .60, 1.] + [0., 0., .35]

    def smooth(v):
        return v * v * (3. - 2. * v)

    atlas_channels = {}
    for ob in mesh_objects:
        mesh = ob.data
        old_uv = mesh.uv_layers.get("LockedSourceUV")
        # Join and Smart UV Project can make a different channel active
        # than the requested pre-join name. The common baker writes to
        # the active channel, and that exact channel must reach runtime UV0.
        new_uv = mesh.uv_layers.active
        if old_uv is None or new_uv is None or old_uv.name == new_uv.name:
            raise ValueError("Could not reconstruct baked wreck UVs")
        atlas_channels[ob.name] = new_uv.name
        mesh.calc_loop_triangles()
        for tri in mesh.loop_triangles:
            original_uv = np.array([tuple(old_uv.data[i].uv) for i in tri.loops], np.float64)
            original_sides = original_uv[1:] - original_uv[0]
            if abs(np.linalg.det(original_sides)) < 1e-10:
                continue
            baked_uv = np.array([tuple(new_uv.data[i].uv) for i in tri.loops], np.float64)
            new_sides = baked_uv[1:] - baked_uv[0]
            if abs(np.linalg.det(new_sides)) < 1e-10:
                continue
            low = np.floor(baked_uv.min(0) * [width, height]).astype(int).clip([0,0], [width,height])
            high = np.ceil(baked_uv.max(0) * [width, height]).astype(int).clip([0,0], [width,height])
            if np.any(high <= low):
                continue
            ys, xs = np.mgrid[low[1]:high[1], low[0]:high[0]]
            sample = (np.stack((xs, ys), axis=-1) + .5) / [width, height]
            weights = (sample - baked_uv[0]) @ np.linalg.inv(new_sides)
            inside = ((weights > -1e-6).all(axis=-1) & (weights.sum(-1) < 1. + 1e-6))
            if not np.any(inside):
                continue
            weights = weights[inside]
            world = np.array([tuple(ob.matrix_world @ mesh.vertices[i].co) for i in tri.vertices])
            pos = world[0] + weights @ (world[1:] - world[0])
            src_uv = original_uv[0] + weights @ original_sides
            src_xy = np.floor(np.mod(src_uv, 1.) * [w_source, h_source]).astype(int)
            paint = original[src_xy[:,1], src_xy[:,0], :3]
            luminance = (paint @ [.23, .66, .11])[:,None]
            paint = (.81 * paint + .19 * luminance) * .84
            unit = 1 + spec.seed * .004
            mottling = .64 * np.sin(pos @ [14.1, 9.2, 6.1] * unit) + .36 * np.cos(pos @ [31.9,-11.8,23.4])
            texture = np.sin(pos @ [144.7, 112.8, 210.9] + spec.seed) * np.sin(pos @ [210.2,-105.4,81.9])
            heat = 1. - (np.linalg.norm((pos - heat_source) * [.83, 1., .92], axis=1)
                         + .11 * mottling) / spec.heat_radius_m
            plume = 1. - (np.linalg.norm((pos - plume_source) * [1., 1.15, 1.], axis=1)
                          + .095 * mottling) / (spec.heat_radius_m * .83)
            heat = np.maximum(heat, plume * .85)
            blackened = smooth(np.clip((heat - .04) / .69, 0., 1.))
            rust = smooth(np.clip((heat - .02) / .21, 0., 1.)) * (1. - blackened)
            rust *= .65 + .27 * texture
            oxidation = np.array([.32, .137, .063]) * (1. + .25 * texture[:,None])
            fresh = paint * (1. - rust[:,None]) + oxidation * rust[:,None]
            scale = .069 + .062 * (texture * .5 + .5)
            soot = scale[:,None] * [.95, .82, .72]
            result = fresh * (1. - blackened[:,None]) + soot * blackened[:,None]
            albedo[ys[inside], xs[inside], :3] = np.clip(result, 0., 1.)
            filled[ys[inside], xs[inside]] = True

    # Extend the corrected plates two pixels into the bake gutter. Keep the
    # other authored mesh islands and existing baked interior fully intact.
    for repeat in range(2):
        grown = filled.copy()
        for axis in (0, 1):
            for shift in (-1, 1):
                reach = np.roll(filled, shift, axis=axis) & ~grown
                albedo[reach] = np.roll(albedo, shift, axis=axis)[reach]
                grown |= reach
        filled = grown
    replacement = bpy.data.images.new(spec.asset_id + "-corrected-baked-albedo", width, height)
    replacement.pixels.foreach_set(albedo.ravel())
    replacement.update()
    replacement.filepath_raw = str(out / (spec.asset_id + "-corrected-baked-albedo.png"))
    replacement.file_format = "PNG"
    replacement.save()
    replacement.pack()
    for ob in mesh_objects:
        for material in ob.data.materials:
            for node in material.node_tree.nodes:
                if node.type == 'TEX_IMAGE' and node.image == baseline:
                    node.image = replacement
        # Runtime UV0 is the baked map. Exact stock UVs live in the editable master.
        keep = atlas_channels[ob.name]
        obsolete = [layer.name for layer in ob.data.uv_layers if layer.name != keep]
        for name in obsolete:
            layer = ob.data.uv_layers.get(name)
            if layer is not None:
                ob.data.uv_layers.remove(layer)
        ob.data.uv_layers.active = ob.data.uv_layers[keep]
        ob.data.uv_layers.active.active_render = True


def build(spec, ggbot):
    reset()
    out = WRECKS / spec.asset_id
    out.mkdir(parents=True, exist_ok=True)
    vertices, faces, original, provenance = read_vehicle(spec, ggbot)
    reference_bounds = bounds(vertices)
    source_file = WRECKS / "source" / (spec.asset_id + "-source-atlas.png")
    source_file.parent.mkdir(parents=True, exist_ok=True)
    source_file.write_bytes(original)
    image = bpy.data.images.load(str(source_file))
    image.pack()
    materials = make_assets(image, spec)
    opening = set(spec.glass_faces)
    if max(opening) >= len(faces):
        raise ValueError(f"Broken window identifiers for {spec.asset_id}")
    # The exterior remains the actual source geometry. Remove only selected glazing
    # and push a few hot panel vertices inward while keeping silhouette extremes.
    if spec.family == "GGBot":
        for vertex in vertices:
            if (spec.heat_origin_m[1] - .22 < vertex.y < spec.heat_origin_m[1] + .18
                    and .47 < vertex.z < .69 and .47 < abs(vertex.x) < .63):
                vertex.x *= .972
    make_shell(spec, vertices, faces, opening, materials)
    interior(spec, materials)
    for ob in list(bpy.context.scene.objects):
        if ob.type != "MESH":
            continue
        remove_degenerate_faces(ob)
        # Retain original loop UVs for evaluating the source paint texture.
        baked = ob.data.uv_layers.get("WreckBakeUV")
        if baked is None:
            # Primitive operators may create their own default UVMap. They
            # have procedural finishes and need only the common bake channel.
            for name in [layer.name for layer in ob.data.uv_layers]:
                old = ob.data.uv_layers.get(name)
                if old is not None:
                    ob.data.uv_layers.remove(old)
            baked = ob.data.uv_layers.new(name="WreckBakeUV", do_init=False)
        ob.data.uv_layers.active = baked
        baked.active_render = True
    anchors = [{"id": "ground", "position": [0, 0, 0], "normal": [0, 0, -1],
                "tangent": [1, 0, 0], "family": "floor-surface"}]
    bpy.context.preferences.filepaths.save_version = 0
    bpy.ops.file.pack_all()
    bpy.ops.wm.save_as_mainfile(filepath=str(out / (spec.asset_id + "-editable.blend")))
    path, meshes, _ = atlas_export(spec.asset_id, out, anchors, 1024)
    repaint_native_panels(meshes, image, spec, out)
    bpy.ops.export_scene.gltf(filepath=str(path), export_format="GLB", use_selection=True,
                              export_extras=True, export_animations=False)
    bpy.ops.file.pack_all()
    bpy.ops.wm.save_as_mainfile(filepath=str(out / (spec.asset_id + "-source.blend")))
    record = {
        "id": spec.asset_id, "path": path.relative_to(ROOT).as_posix(),
        "role": "burned-out-vehicle", "category": "city-vehicle-wreck",
        "plot_id": "plot-5", "anchors": anchors, "organic": False,
        "placement_kind": "snap-component", "isolated_atlas_cells": True,
        "local_bounds_z_up": [[r - .0001 for r in reference_bounds[0]],
                              [r + .0001 for r in reference_bounds[1]]],
        "source_bounds_z_up": reference_bounds, "source": provenance,
        "removed_source_glazing_faces": sorted(opening),
        "surface_authoring": "Native source panel UVs transferred with local heat, plume, soot and oxide fields into a 1024 atlas",
        "sha256": digest(path.read_bytes()),
    }
    save_json(out / "authored-contract.json", record)
    render_export(path, PREVIEWS / spec.asset_id, front_positive_y=spec.family == "Kenney",
                  resolution=(700, 625), close_target=(0, spec.heat_origin_m[1] * .58, .67))
    print("CITY_WRECK", spec.asset_id, flush=True)


def inspect_staged():
    contracts = {}
    for path in sorted(WRECKS.glob("*/authored-contract.json")):
        row = json.loads(path.read_text(encoding="utf-8"))
        contracts[row["id"]] = row
    save_json(ROOT / "data/city-vehicle-wrecks.json", {"schema_version": 1, "parts": list(contracts.values())})
    save_json(ROOT / "data/city-vehicle-wreck-contracts.json", contracts)
    refs = json.loads(REFERENCE_INSPECTION.read_text(encoding="utf-8"))
    rows = [row for row in refs if row["category"].startswith("reference-")]
    for ident, contract in contracts.items():
        path = (ROOT / contract["path"]).resolve()
        # The common inspector reimports the exported vehicle.
        row = inspect({"id": ident, "category": contract["category"], "path": str(path)})
        total_bounds = [[fn(m["bounds"][i][a] for m in row["meshes"]) for a in range(3)]
                        for i, fn in enumerate((min, max))]
        row["scale_check"] = {
            "reference_bounds": contract["source_bounds_z_up"],
            "export_bounds": total_bounds,
            "maximum_axis_change_m": max(abs(a-b) for a,b in
                zip(sum(total_bounds, []), sum(contract["source_bounds_z_up"], []))),
        }
        if row["scale_check"]["maximum_axis_change_m"] > .028 or abs(total_bounds[0][2]) > .001:
            row["inspection_error"] = "Export leaves the source street silhouette or fails ground contact"
        else:
            row["cabin_check"] = check_glass_aperture(contract)
            if not row["cabin_check"]["windshield_open"]:
                row["inspection_error"] = "Export has a blocked windshield clearance lane"
        rows.append(row)
    save_json(ROOT / "reports/city-vehicle-wreck-inspection.json", rows)


def check_glass_aperture(contract):
    """Cast a real central windshield ray through the scene just reimported by inspect."""
    points, polygons = [], []
    for ob in bpy.context.scene.objects:
        if ob.type != "MESH":
            continue
        start = len(points)
        points.extend(ob.matrix_world @ v.co for v in ob.data.vertices)
        polygons.extend(tuple(start + i for i in poly.vertices) for poly in ob.data.polygons)
    tree = BVHTree.FromPolygons(points, polygons)
    is_truck = contract["source"]["artist"] == "Kenney"
    origin_y, height, direction, length = (.99, .70, -1, .29) if is_truck else (-1.24, .93, 1, .83)
    lanes = [tree.ray_cast(Vector((x, origin_y, height)), Vector((0, direction, 0)), length)[0] is None
             for x in (-.16, 0, .16)]
    return {"source_windshield_lane_samples": lanes, "windshield_open": sum(lanes) >= 2}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ids", nargs="*", metavar="asset-id")
    parser.add_argument("--ggbot-archive", type=Path)
    args = parser.parse_args(sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else [])
    ggbot = args.ggbot_archive or (GGBOT if GGBOT.is_file() else WRECKS / "source/psx-style-cars.zip")
    known = {v.asset_id for v in VEHICLES}
    if set(args.ids) - known:
        parser.error("unknown asset: " + ", ".join(sorted(set(args.ids) - known)))
    for spec in VEHICLES:
        if not args.ids or spec.asset_id in args.ids:
            build(spec, ggbot)
    inspect_staged()


if __name__ == "__main__":
    main()
