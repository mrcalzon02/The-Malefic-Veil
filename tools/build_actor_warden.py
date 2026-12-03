"""Author and inspect an original articulated Unraveled Warden in Blender 5.

From the checkout:
  blender -b -t 4 --python-exit-code 1 --python tools/build_actor_warden.py
  blender -b -t 4 --python-exit-code 1 --python tools/build_actor_warden.py -- --inspect
Optional --output points both commands at the same candidate staging directory.
"""
import argparse
import hashlib
import json
import math
from pathlib import Path
import struct
import sys

import bpy
import numpy as np
from mathutils import Vector

CLIPS = {"idle": 60, "walk": 27}
FPS = 30
WALK_CYCLE_METRES = .96
MODEL_NAME = "unraveled-warden"

# Per-model atlas patches. Aged workshop canvas, dark fatigues, salvage plate,
# tape and rubber have separate surface recipes and color histories.
SURFACES = {
    "indigo": ((.165, .222, .25), "cloth", .94),
    "denim": ((.194, .241, .28), "cloth", .96),
    "blue-knee": ((.28, .34, .37), "sewn", .92),
    "elbow": ((.14, .18, .18), "cloth", .96),
    "webbing": ((.30, .29, .23), "weave", .95),
    "edge-binding": ((.27, .34, .33), "sewn", .93),
    "leather": ((.18, .16, .14), "leather", .87),
    "soles": ((.12, .14, .13), "rubber", .89),
    "thumb": ((.30, .27, .22), "leather", .85),
    "visor": ((.34, .30, .18), "lens", .30),
    "goggle-gasket": ((.11, .15, .15), "rubber", .91),
    "helmet": ((.29, .34, .33), "paint", .51),
    "fight-mask": ((.31, .30, .23), "sewn", .95),
    "breather": ((.24, .29, .29), "motor", .60),
    "pump-gray": ((.43, .49, .45), "steel", .50),
    "salvage-blue": ((.27, .382, .425), "steel", .53),
    "road-ochre": ((.64, .48, .20), "road", .67),
    "stripped-knee": ((.49, .50, .45), "steel", .63),
    "repaired-shin": ((.29, .38, .36), "steel", .59),
    "brass-clip": ((.49, .40, .25), "steel", .57),
    "pack": ((.35, .37, .28), "sewn", .96),
    "pack-flap": ((.42, .43, .31), "sewn", .97),
    "roll": ((.41, .37, .26), "cloth", .99),
    "small-pouch": ((.37, .32, .23), "sewn", .95),
    "tape": ((.65, .57, .40), "weave", .93),
    "edge-scrap": ((.35, .37, .32), "steel", .60),
    "signal": ((.54, .27, .14), "paint", .50),
    "shoe-toe": ((.26, .22, .18), "leather", .83),
}
TILES = list(SURFACES)
IMAGE_SIZE = 1024
CELL_SIZE = 128
PADDING = 6


def normalized_noise(rng, x, y, frequency):
    axis = np.linspace(0, 1, frequency)
    lattice = rng.uniform(-1, 1, (frequency, frequency))
    horizontal = np.stack([np.interp(x[0], axis, row) for row in lattice])
    return np.stack([np.interp(y[:, 0], axis, col) for col in horizontal.T], axis=1)


def surface_patch(name, index):
    base, kind, _ = SURFACES[name]
    ys, xs = np.mgrid[:CELL_SIZE, :CELL_SIZE]
    x, y = xs / (CELL_SIZE - 1), ys / (CELL_SIZE - 1)
    rng = np.random.default_rng(40419 + index * 1063)
    coarse = normalized_noise(rng, x, y, 6)
    middle = normalized_noise(rng, x, y, 13)
    fine = rng.normal(0, .011, x.shape)
    wear = np.minimum.reduce([x, 1 - x, y, 1 - y])
    strength = coarse * .036 + middle * .016 + fine
    maps = np.broadcast_to(base, (*x.shape, 3)).copy()
    if kind in {"cloth", "sewn", "weave", "leather", "rubber"}:
        weave = np.cos(xs * math.pi / 2.6) * np.cos(ys * math.pi / 2.0)
        strength += weave * (.011 if kind != "rubber" else .004)
        folds = .5 + .5 * np.cos(14 * x + 6 * y + coarse * .8)
        strength -= (folds ** 8) * (.024 if kind == "cloth" else .015)
        dirt = np.clip(.68 - y + coarse * .17, 0, .6)
        maps += dirt[..., None] * np.array([.042, .016, -.017])
        if kind in {"sewn", "weave"}:
            seam = np.abs(wear - .106) < .014
            stitch = seam & ((xs + ys) % 10 < 4)
            shadow = (wear > .077) & (wear < .096)
            strength += stitch * .076 - shadow * .050
    if kind in {"paint", "steel", "road", "motor"}:
        edge_wear = np.clip(.18 - wear, 0, .18) / .18
        exposed = np.clip((coarse + .42 * middle + edge_wear * .72 - .57) * 1.8, 0, 1)
        oxidized = np.clip((coarse * .55 - middle * .63 + edge_wear * .58 - .59) * 2, 0, .65)
        maps += exposed[..., None] * np.array([.15, .15, .13])
        maps += oxidized[..., None] * np.array([.15, .016, -.108])
        for _ in range(25):
            sx, sy = rng.uniform(.05, .95, 2)
            length, slope = rng.uniform(.022, .18), rng.uniform(-.28, .39)
            dx = x - sx
            scratch = (np.abs(dx) < length) & (np.abs(y - sy - slope * dx) < .006)
            strength += scratch * rng.uniform(-.036, .076)
        if kind == "road":
            band = (np.abs(y - (.24 + .31 * x)) < .10) & (middle > -.52)
            maps[band] = (.74, .69, .49)
            strength -= band * .025
        if kind == "motor":
            shadow = (np.cos(y * 26 * math.pi) > .64) & (x < .84) & (x > .16)
            strength -= shadow * .061
    if kind == "lens":
        strength += np.clip(y - .37, 0, .6) * .21 - np.abs(x - .4) * .09
        strength -= (wear < .09) * .075
    maps += strength[..., None]
    return np.clip(maps, 0, 1)


def make_materials(out):
    atlas = np.full((IMAGE_SIZE, IMAGE_SIZE, 4), .24, dtype=np.float32)
    atlas[:, :, 3] = 1
    for index, name in enumerate(TILES):
        x0, y0 = (index % 8) * CELL_SIZE, (index // 8) * CELL_SIZE
        atlas[y0:y0 + CELL_SIZE, x0:x0 + CELL_SIZE, :3] = surface_patch(name, index)
    image = bpy.data.images.new("Warden original salvage atlas", IMAGE_SIZE, IMAGE_SIZE, alpha=False)
    image.pixels.foreach_set(atlas.ravel())
    image.filepath_raw = str(out / "warden-atlas.png")
    image.file_format = "PNG"
    image.save()
    image.pack()
    materials = {}
    for name, (_, kind, roughness) in SURFACES.items():
        material = bpy.data.materials.new(name.replace("-", " ").title())
        material.use_nodes = True
        bsdf = material.node_tree.nodes.get("Principled BSDF")
        bsdf.inputs["Roughness"].default_value = roughness
        bsdf.inputs["Metallic"].default_value = .42 if kind in {"steel", "motor"} else .16 if kind == "paint" else 0
        texture = material.node_tree.nodes.new("ShaderNodeTexImage")
        texture.image = image
        texture.interpolation = "Closest"
        material.node_tree.links.new(texture.outputs["Color"], bsdf.inputs["Base Color"])
        materials[name] = material
    return materials


def empty(name, parent=None, location=(0, 0, 0)):
    obj = bpy.data.objects.new(name, None)
    bpy.context.collection.objects.link(obj)
    obj.parent = parent
    obj.location = location
    obj.empty_display_size = .06
    return obj


def shape(name, parent, points, faces, patch, materials):
    mesh = bpy.data.meshes.new(name)
    mesh.from_pydata(points, [], faces)
    mesh.update()
    object_ = bpy.data.objects.new(name, mesh)
    bpy.context.collection.objects.link(object_)
    object_.parent = parent
    mesh.materials.append(materials[patch])
    uv = mesh.uv_layers.new(name="Warden atlas")
    tile = TILES.index(patch)
    tile_x, tile_y = tile % 8, tile // 8
    lo = [min(point[axis] for point in points) for axis in range(3)]
    size = [max(point[axis] for point in points) - lo[axis] for axis in range(3)]
    for polygon in mesh.polygons:
        omitted = max(range(3), key=lambda axis: abs(polygon.normal[axis]))
        u_axis, v_axis = [axis for axis in range(3) if axis != omitted]
        for loop_id in polygon.loop_indices:
            point = points[mesh.loops[loop_id].vertex_index]
            u = (point[u_axis] - lo[u_axis]) / max(size[u_axis], 1e-5)
            v = (point[v_axis] - lo[v_axis]) / max(size[v_axis], 1e-5)
            if polygon.normal[omitted] > 0:
                u = 1 - u
            uv.data[loop_id].uv = ((tile_x * CELL_SIZE + PADDING + u * (CELL_SIZE - 2 * PADDING)) / IMAGE_SIZE,
                                   (tile_y * CELL_SIZE + PADDING + v * (CELL_SIZE - 2 * PADDING)) / IMAGE_SIZE)
    return object_


def loft(name, parent, rows, patch, materials, sides=8, offset=math.pi / 8):
    points = []
    for z, x, y, half_x, half_y in rows:
        points += [(x + half_x * math.cos(offset + i * math.tau / sides),
                    y + half_y * math.sin(offset + i * math.tau / sides), z) for i in range(sides)]
    faces = [tuple(reversed(range(sides)))]
    for row in range(len(rows) - 1):
        lower = row * sides
        upper = lower + sides
        for i in range(sides):
            after = (i + 1) % sides
            faces.append((lower + i, lower + after, upper + after, upper + i))
    faces.append(tuple(range(len(points) - sides, len(points))))
    return shape(name, parent, points, faces, patch, materials)


def capsule(name, parent, origin, size, patch, materials, sides=6, bevel=.20):
    x, y, z = origin
    dx, dy, dz = [n / 2 for n in size]
    return loft(name, parent, [(z - dz, x, y, dx * (1 - bevel), dy * (1 - bevel)),
        (z - dz * (1 - bevel), x, y, dx, dy), (z + dz * (1 - bevel), x, y, dx, dy),
        (z + dz, x, y, dx * (1 - bevel), dy * (1 - bevel))], patch, materials, sides)


def plate(name, parent, outline, depth, patch, materials, thickness=.021, bevel=.20):
    # The plate's drawn silhouette sits in local X/Z, with its face toward -Y.
    cx = sum(p[0] for p in outline) / len(outline)
    cz = sum(p[1] for p in outline) / len(outline)
    polygon = list(outline)
    area = sum(a[0] * b[1] - b[0] * a[1] for a, b in zip(polygon, polygon[1:] + polygon[:1]))
    if area < 0:
        polygon.reverse()
    count = len(polygon)
    points = []
    for y, inset in [(depth, bevel), (depth + thickness * .24, 0), (depth + thickness, .07)]:
        points += [(x + (cx - x) * inset, y, z + (cz - z) * inset) for x, z in polygon]
    faces = [tuple(range(count))]
    for offset in (0, count):
        for i in range(count):
            nxt = (i + 1) % count
            faces.append((offset + nxt, offset + i, offset + i + count, offset + nxt + count))
    faces.append(tuple(reversed(range(count * 2, count * 3))))
    return shape(name, parent, points, faces, patch, materials)


def band(name, parent, start, end, width, patch, materials, outer_y=.0):
    a, b = Vector(start), Vector(end)
    across = (b - a).normalized()
    side = Vector((-across.z, 0, across.x)) * width / 2
    p = [a - side, b - side, b + side, a + side]
    return plate(name, parent, [(v.x, v.z) for v in p], outer_y, patch, materials, .012, .10)


def routed_harness(name, parent, anchors, width, materials):
    """Make a webbing strip whose face turns over the shoulder and into the carrier."""
    centers = [Vector(p) for p in anchors]
    points = []
    for i, center in enumerate(centers):
        tangent = (centers[min(len(centers) - 1, i + 1)] - centers[max(0, i - 1)]).normalized()
        transverse = (Vector((1, 0, 0)) - tangent * tangent.x).normalized()
        outside = transverse.cross(tangent).normalized()
        left, right = center - transverse * width / 2, center + transverse * width / 2
        points.extend([tuple(v) for v in (left, right, right - outside * .011, left - outside * .011)])
    faces = [(3, 2, 1, 0)]
    for i in range(len(centers) - 1):
        for j in range(4):
            n = (j + 1) % 4
            faces.append((i * 4 + j, i * 4 + n, (i + 1) * 4 + n, (i + 1) * 4 + j))
    faces.append(tuple(range(len(points) - 4, len(points))))
    return shape(name, parent, points, faces, "webbing", materials)


def stud(name, parent, x, y, z, material, materials):
    p = [(x + .011 * math.cos(i * math.tau / 6), z + .011 * math.sin(i * math.tau / 6)) for i in range(6)]
    return plate(name, parent, p, y, material, materials, .011, .30)


def build_model(materials):
    root = empty("Warden_Root")
    # Blender +Y becomes glTF -Z. The authoring-space face is local -Y.
    root.rotation_euler.z = math.pi
    root["metres"] = True
    root["gltf_forward"] = "-Z"
    root["gltf_up"] = "+Y"
    root["walk_cycle_metres"] = WALK_CYCLE_METRES
    root["source"] = "Original authored Unraveled Warden. No external mesh or texture inputs."
    hips = empty("Pelvis", root, (0, 0, .909))
    torso = empty("Torso", hips, (0, 0, .074))
    head = empty("Helmet", torso, (0, -.003, .548))
    capsule("Repaired trouser seat", hips, (0, .010, -.023), (.327, .211, .176), "denim", materials)
    capsule("Padded duty belt", hips, (0, -.004, .054), (.36, .246, .069), "webbing", materials)
    capsule("Belt buckle", hips, (.016, -.126, .053), (.053, .028, .036), "brass-clip", materials, 6)
    capsule("Hip tool pouch", hips, (.167, -.008, -.045), (.111, .107, .151), "small-pouch", materials)
    capsule("Rolled tie-off", hips, (-.177, .021, -.027), (.056, .069, .096), "roll", materials, 6)
    loft("Jacket shell with high neck", torso, [(0, 0, .001, .153, .096), (.13, 0, 0, .181, .118),
        (.29, 0, .007, .209, .131), (.389, 0, .009, .213, .123),
        (.451, 0, .004, .185, .109), (.505, 0, -.002, .081, .076)], "indigo", materials)
    capsule("Fleece collar", torso, (0, -.006, .503), (.159, .162, .114), "edge-binding", materials)
    chest = [(-.170, .329), (-.122, .389), (.031, .380), (.114, .337), (.129, .237),
             (.050, .200), (-.148, .228)]
    plate("Cut heater casing", torso, chest, -.146, "salvage-blue", materials, .046, .15)
    plate("Bolted repair splint", torso, [(-.115, .314), (-.035, .351), (.027, .333),
        (.027, .279), (-.056, .269), (-.112, .292)], -.174, "pump-gray", materials, .032, .15)
    for x, z in [(-.108, .332), (.009, .326), (-.095, .289), (.088, .325), (-.114, .247), (.097, .246)]:
        stud("Chest rivet", torso, x, -.179 if -.1 < x < .03 and z > .27 else -.152, z,
             "edge-scrap", materials)
    routed_harness("Right carrier strap", torso, [(.120, -.073, .021), (.146, -.106, .124),
        (.137, -.143, .240), (.141, -.121, .358), (.134, -.094, .417),
        (.133, -.055, .457), (.120, .035, .469), (.111, .120, .423), (.099, .218, .365)], .038, materials)
    routed_harness("Left carrier strap", torso, [(-.102, -.085, .025), (-.098, -.105, .140),
        (-.115, -.155, .222), (-.138, -.156, .313), (-.140, -.103, .397),
        (-.130, -.053, .457), (-.114, .034, .470), (-.106, .119, .431), (-.094, .217, .366)], .038, materials)
    band("Pouch webbing", torso, (-.115, 0, .143), (.122, 0, .131),
         .034, "webbing", materials, -.117)
    capsule("Scrounged radio", torso, (.147, -.134, .380), (.061, .049, .108), "breather", materials, 6)
    capsule("Radio status pane", torso, (.148, -.160, .402), (.019, .008, .024), "signal", materials, 6)
    capsule("Radio aerial", torso, (.153, -.131, .468), (.013, .013, .085), "goggle-gasket", materials, 6)
    capsule("Chest ditty bag", torso, (.019, -.123, .116), (.128, .059, .106), "small-pouch", materials)
    capsule("Back carrier", torso, (.008, .157, .266), (.293, .151, .320), "pack", materials)
    capsule("Stitched flap", torso, (.008, .199, .360), (.269, .125, .096), "pack-flap", materials)
    capsule("Stowed fabric roll", torso, (-.004, .172, .439), (.274, .105, .085), "roll", materials)
    capsule("Hard spare-cell pouch", torso, (-.118, .204, .187), (.087, .072, .156), "salvage-blue", materials)
    capsule("Pack latch", torso, (.007, .251, .309), (.046, .014, .068), "brass-clip", materials, 6)
    for x in (-.078, .087):
        capsule("Pack tension strap", torso, (x, .223, .287), (.033, .038, .294), "webbing", materials, 6)
        capsule("Roll tie", torso, (x, .176, .447), (.028, .116, .093), "webbing", materials, 6)
    # High visibility comes from selectively reused roadside metal and warm lenses.
    loft("Helmet shell profile", head, [(0, 0, .007, .072, .071), (.049, 0, .004, .091, .092),
        (.133, 0, .007, .104, .101), (.197, 0, .012, .108, .102),
        (.242, 0, .018, .087, .088), (.264, 0, .019, .054, .063)], "helmet", materials, 10, math.pi / 10)
    loft("Lower face balaclava", head, [(-.003, 0, -.020, .068, .060), (.030, 0, -.040, .078, .062),
        (.075, 0, -.029, .091, .080), (.125, 0, -.025, .092, .075)], "fight-mask", materials)
    gasket = [(-.094, .163), (-.073, .182), (.074, .182), (.096, .163), (.085, .115),
              (.035, .107), (0, .117), (-.040, .106), (-.087, .119)]
    plate("Goggle frame", head, gasket, -.114, "goggle-gasket", materials, .039, .11)
    for side in (-1, 1):
        lens = [(side * x, z) for x, z in [(.010, .161), (.024, .172), (.074, .169),
            (.080, .157), (.072, .125), (.028, .124), (.012, .134)]]
        plate("Amber lens", head, lens, -.127, "visor", materials, .020, .12)
        capsule("Strap bracket", head, (side * .089, -.011, .153), (.034, .117, .037),
                "goggle-gasket", materials, 6)
    capsule("Filter intake", head, (.029, -.098, .059), (.108, .047, .058), "breather", materials, 8)
    for z in (.046, .059, .071):
        capsule("Face filter rib", head, (.030, -.122, z), (.081, .010, .006), "edge-scrap", materials, 4)
    plate("Helmet repair plate", head, [(-.068, .197), (-.052, .231), (.016, .241),
        (.069, .218), (.070, .196)], -.085, "pump-gray", materials, .021, .16)
    stud("Helmet crown fastener", head, -.040, -.090, .217, "brass-clip", materials)
    legs, arms = [], []
    for side, label in [(-1, "L"), (1, "R")]:
        upper = empty("UpperArm_" + label, torso, (.204 * side, .008, .385))
        forearm = empty("Forearm_" + label, upper, (0, 0, -.244))
        hand = empty("Hand_" + label, forearm, (0, -.003, -.217))
        capsule("Padded outer sleeve " + label, upper, (.027 * side, 0, -.091),
                (.127, .131, .278), "indigo", materials)
        capsule("Worn upper cuff " + label, upper, (.021 * side, .005, -.216),
                (.106, .111, .082), "blue-knee", materials)
        capsule("Elbow overlap " + label, forearm, (.019 * side, .004, -.027),
                (.114, .121, .114), "elbow", materials)
        loft("Work sleeve " + label, forearm, [(-.231, .023 * side, .004, .040, .041),
            (-.183, .023 * side, .003, .046, .044), (-.089, .017 * side, .001, .052, .048),
            (-.039, .011 * side, .004, .051, .049)], "indigo", materials)
        pad = [(side * x, z) for x, z in [(.006, .051), (.089, .042), (.125, -.015),
            (.108, -.109), (.027, -.123), (-.025, -.052)]]
        if side == -1:
            plate("Asymmetric road-sign shoulder", upper, pad, -.068, "road-ochre", materials, .052, .12)
            capsule("Rolled plate side return", upper, (-.101, -.017, -.034), (.052, .067, .136),
                    "road-ochre", materials, 6)
            stud("Road plate screw", upper, -.049, -.076, .021, "edge-scrap", materials)
            stud("Road plate lower screw", upper, -.063, -.076, -.080, "edge-scrap", materials)
        else:
            slender = [(.87 * x, z * .85) for x, z in pad]
            plate("Pressed smaller shoulder shell", upper, slender, -.065, "salvage-blue", materials, .038, .14)
            stud("Pressed plate fastener", upper, .043, -.074, .013, "brass-clip", materials)
        if side == -1:
            band("Forearm tape repair", forearm, (-.048, 0, -.176), (.008, 0, -.151),
                 .027, "tape", materials, -.047)
        else:
            capsule("Forearm shield panel", forearm, (.025, -.040, -.104), (.078, .036, .139),
                    "repaired-shin", materials, 8)
        capsule("Work glove " + label, hand, (.022 * side, -.001, -.043),
                (.080, .071, .130), "leather", materials)
        capsule("Leather knuckles " + label, hand, (.028 * side, -.025, -.064),
                (.068, .029, .055), "thumb", materials, 6)
        capsule("Glove thumb " + label, hand, (-.015 * side, -.024, -.057),
                (.030, .042, .061), "thumb", materials, 6)
        arms.append((side, upper, forearm, hand))

        hip = empty("Thigh_" + label, hips, (.099 * side, 0, -.002))
        knee = empty("Shin_" + label, hip, (0, 0, -.425))
        ankle = empty("Boot_" + label, knee, (0, 0, -.414))
        loft("Trouser thigh " + label, hip, [(-.445, 0, .006, .063, .067),
            (-.358, 0, .011, .070, .074), (-.225, .001 * side, .015, .077, .082),
            (-.081, .001 * side, .005, .088, .095), (.009, 0, .004, .088, .095)],
            "denim", materials)
        capsule("Knee fabric overlap " + label, knee, (0, .005, -.007),
                (.143, .155, .132), "denim", materials)
        loft("Trouser calf " + label, knee, [(-.420, 0, .006, .051, .062),
            (-.322, 0, .015, .060, .061), (-.204, 0, .018, .068, .066),
            (-.094, 0, .021, .071, .067), (-.031, 0, .012, .060, .061)], "denim", materials)
        capsule("Boot gaiter cuff " + label, knee, (0, .011, -.356),
                (.146, .160, .139), "leather", materials)
        knee_outline = [(-.056, .016), (-.041, .058), (.043, .055), (.064, .020),
                        (.055, -.053), (.012, -.065), (-.056, -.041)]
        plate("Salvage kneecap " + label, knee, knee_outline, -.078 if side < 0 else -.071,
              "stripped-knee" if side < 0 else "repaired-shin", materials, .036, .16)
        stud("Knee strap peg " + label, knee, .020 * side, -.082, -.027, "edge-scrap", materials)
        if side == -1:
            plate("Lower leg splint", knee, [(-.034, -.105), (.053, -.099), (.054, -.190),
                (.027, -.248), (-.037, -.218)], -.055, "repaired-shin", materials, .025, .14)
        else:
            band("Wrapped calf repair", knee, (-.040, 0, -.233), (.045, 0, -.177),
                 .037, "tape", materials, -.056)
        loft("Worn rubber sole " + label, ankle, [(-.111, 0, -.059, .078, .148),
            (-.090, 0, -.059, .079, .152), (-.074, 0, -.059, .077, .146)], "soles", materials)
        loft("Laced boot upper " + label, ankle, [(-.080, 0, -.060, .073, .139),
            (-.050, 0, -.061, .074, .137), (-.012, 0, -.036, .064, .110),
            (.031, 0, -.011, .057, .074), (.074, 0, -.003, .055, .063)], "leather", materials)
        capsule("Repaired toe cap " + label, ankle, (0, -.145, -.048),
                (.122, .108, .069), "shoe-toe", materials)
        for lacing, y in enumerate((-.099, -.078, -.057)):
            capsule("Leather lace " + label, ankle, (0, y, .005 + lacing * .012),
                    (.068, .010, .010), "webbing", materials, 4)
        legs.append((side, hip, knee, ankle))
    return root, hips, torso, head, arms, legs


def limb_angles(y, z, thigh=.425, shin=.414):
    dist = min(math.hypot(y, z), thigh + shin - .0005)
    if dist <= abs(thigh - shin):
        raise ValueError("Invalid Warden joint reach")
    alpha = math.atan2(y, -z)
    toward_knee = math.acos((dist * dist + thigh * thigh - shin * shin) / (2 * dist * thigh))
    a = alpha - toward_knee
    knee_y, knee_z = math.sin(a) * thigh, -math.cos(a) * thigh
    b = math.atan2(y - knee_y, -(z - knee_z))
    return a, b - a


def pose(rig, clip, phase):
    _, hips, torso, head, arms, legs = rig
    angle = phase * math.tau
    walking = clip == "walk"
    hips.location.z = (.916 - .008 * math.cos(2 * angle)) if walking else (.927 + .003 * math.sin(angle))
    torso.rotation_euler.x = -.045 + (.027 * math.cos(2 * angle) if walking else .016 * math.sin(angle))
    torso.rotation_euler.z = .079 * math.sin(angle) if walking else .017 * math.sin(angle)
    head.rotation_euler.x = .029 * math.sin(2 * angle) if walking else .017 * math.sin(angle)
    head.rotation_euler.z = -.065 * math.sin(angle) if walking else -.026 * math.sin(angle)
    for side, arm, elbow, hand in arms:
        swing = -.34 * math.cos(angle) * side if walking else .025 * math.sin(angle) * side
        arm.rotation_euler = (swing + .040, -.105 * side, .012 * side)
        elbow.rotation_euler.x = -.123 - (max(0., -swing) * .38)
        hand.rotation_euler.x = .027 if walking else 0
    for side, hip, knee, boot in legs:
        toe_lift = 0.
        if walking:
            phase_offset = phase + (.5 if side > 0 else 0.)
            t = phase_offset % 1.
            if t < .5:
                y = -.24 + .96 * t
                height = 0.
            else:
                local = (t - .5) * 2
                y = .24 - .48 * (local * local * (3 - 2 * local))
                peak = math.sin(local * math.pi)
                height = .080 * peak ** 1.6
                toe_lift = -.15 * peak
        else:
            y = .018 * side
            height = 0.
        hip_angle, knee_angle = limb_angles(y, .113 + height - (hips.location.z - .002))
        hip.rotation_euler.x = hip_angle
        knee.rotation_euler.x = knee_angle
        boot.rotation_euler.x = -hip_angle - knee_angle + toe_lift


def animate(rig):
    _, hips, torso, head, arms, legs = rig
    objects = (hips, torso, head, *(obj for group in arms + legs for obj in group[1:]))
    for clip, length in CLIPS.items():
        for obj in objects:
            obj.animation_data_create()
            obj.animation_data.action = bpy.data.actions.new(obj.name + "_" + clip)
        for keyframe in range(length + 1):
            pose(rig, clip, keyframe / length)
            for obj in objects:
                obj.keyframe_insert("location", frame=keyframe + 1, group=obj.name)
                obj.keyframe_insert("rotation_euler", frame=keyframe + 1, group=obj.name)
        for obj in objects:
            animation = obj.animation_data
            action = animation.action
            track = animation.nla_tracks.new()
            track.name = clip
            track.strips.new(clip, 1, action)
            track.mute = True
            animation.action = None
    pose(rig, "idle", 0)
    return objects


def model_json(path):
    content = path.read_bytes()
    length, chunk = struct.unpack_from("<I4s", content, 12)
    if content[:4] != b"glTF" or chunk != b"JSON":
        raise ValueError("Invalid GLB")
    return json.loads(content[20:20 + length])


def atlas_dimensions(glb, source):
    """Read the dimensions of the exact embedded PNG, even when Blender loads it lazily."""
    data = glb.read_bytes()
    json_size = struct.unpack_from("<I", data, 12)[0]
    binary_start = 20 + json_size
    _, binary_type = struct.unpack_from("<I4s", data, binary_start)
    if binary_type != b"BIN\x00":
        raise ValueError("The runtime Warden needs an embedded image")
    dimensions = []
    for image in source["images"]:
        view = source["bufferViews"][image["bufferView"]]
        offset = binary_start + 8 + view.get("byteOffset", 0)
        sig = data[offset:offset + 8]
        if sig != b"\x89PNG\r\n\x1a\n" or data[offset + 12:offset + 16] != b"IHDR":
            raise ValueError("Expected an embedded PNG atlas")
        dimensions.append(struct.unpack_from(">II", data, offset + 16))
    return dimensions


def combine_rigid_parts(driven):
    """Export one material-preserving mesh for each animated segment."""
    for pivot in driven:
        meshes = [obj for obj in pivot.children if obj.type == "MESH"]
        if not meshes:
            continue
        bpy.ops.object.select_all(action="DESELECT")
        for obj in meshes:
            obj.select_set(True)
        bpy.context.view_layer.objects.active = meshes[0]
        if len(meshes) > 1:
            bpy.ops.object.join()
        meshes[0].name = pivot.name + "_Geometry"


def author(out):
    bpy.ops.wm.read_factory_settings(use_empty=True)
    scene = bpy.context.scene
    scene.unit_settings.system = "METRIC"
    scene.render.fps = FPS
    scene.frame_start = 1
    scene.frame_end = max(CLIPS.values()) + 1
    scene.frame_set(1)
    rig = build_model(make_materials(out))
    driven = animate(rig)
    for obj in driven:
        for track in obj.animation_data.nla_tracks:
            track.mute = track.name != "idle"
    scene.frame_set(1)
    bpy.context.preferences.filepaths.save_version = 0
    bpy.ops.wm.save_as_mainfile(filepath=str(out / (MODEL_NAME + ".blend")), compress=True)
    combine_rigid_parts(driven)
    for obj in driven:
        for track in obj.animation_data.nla_tracks:
            track.mute = False
    bpy.ops.object.select_all(action="SELECT")
    glb = out / (MODEL_NAME + ".glb")
    bpy.ops.export_scene.gltf(filepath=str(glb), export_format="GLB", use_selection=True, export_extras=True,
                             export_animations=True, export_animation_mode="NLA_TRACKS")
    data = model_json(glb)
    print("WARDEN EXPORTED", glb, [a.get("name") for a in data.get("animations", [])])


def camera_at(camera, center, location, scale):
    camera.location = location
    camera.rotation_euler = (Vector(center) - Vector(location)).to_track_quat("-Z", "Y").to_euler()
    camera.data.type = "ORTHO"
    camera.data.ortho_scale = scale


def studio():
    scene = bpy.context.scene
    scene.render.engine = "CYCLES"
    scene.cycles.samples = 12
    scene.cycles.use_denoising = True
    scene.render.image_settings.file_format = "PNG"
    scene.render.resolution_x = 820
    scene.render.resolution_y = 820
    scene.render.resolution_percentage = 100
    scene.view_settings.view_transform = "AgX"
    scene.world = bpy.data.worlds.new("Neutral studio world")
    scene.world.color = (.30, .32, .35)
    bpy.ops.object.camera_add()
    camera = bpy.context.object
    scene.camera = camera
    bpy.ops.mesh.primitive_plane_add(size=200, location=(0, 0, -.007))
    floor = bpy.context.object
    floor_material = bpy.data.materials.new("Studio floor")
    floor_material.use_nodes = True
    floor_material.node_tree.nodes.get("Principled BSDF").inputs["Base Color"].default_value = (.105, .126, .13, 1)
    floor.data.materials.append(floor_material)
    for label, pos, color, power, size in (
        ("Neutral key", (-2.8, 3, 4.7), (1, .94, .86), 450, 3),
        ("Cool offside", (2, .25, 2.7), (.71, .84, 1), 290, 2.5),
        ("Edge and bag", (1, -3.3, 3), (1, .81, .63), 380, 2),
    ):
        bpy.ops.object.light_add(type="AREA", location=pos)
        light = bpy.context.object
        light.name = label
        light.data.energy = power
        light.data.color = color
        light.data.shape = "DISK"
        light.data.size = size
        light.rotation_euler = (Vector((0, 0, .95)) - Vector(pos)).to_track_quat("-Z", "Y").to_euler()
    return camera


def set_clip(objects, clip, phase):
    chosen = []
    for obj in objects:
        if not obj.animation_data:
            continue
        obj.animation_data.action = None
        for track in obj.animation_data.nla_tracks:
            track.mute = track.name != clip
            if not track.mute:
                chosen.extend(track.strips)
    if not chosen:
        raise ValueError("No imported animation tracks for " + clip)
    start = min(strip.frame_start for strip in chosen)
    end = max(strip.frame_end for strip in chosen)
    frame = start + (end - start) * phase
    bpy.context.scene.frame_set(math.floor(frame), subframe=frame % 1)
    bpy.context.view_layer.update()


def bounds(meshes):
    corners = [obj.matrix_world @ vert.co for obj in meshes for vert in obj.data.vertices]
    return [[round(reducer(c[i] for c in corners), 5) for i in range(3)] for reducer in [min, max]]


def inspect(out):
    bpy.ops.wm.read_factory_settings(use_empty=True)
    bpy.context.scene.render.fps = FPS
    glb = out / (MODEL_NAME + ".glb")
    source = model_json(glb)
    bpy.ops.import_scene.gltf(filepath=str(glb))
    objects = tuple(bpy.context.scene.objects)
    meshes = [obj for obj in objects if obj.type == "MESH"]
    triangles = invalid = textured = vertices = 0
    area_total = area_textured = 0.
    for obj in meshes:
        mesh = obj.data
        mesh.calc_loop_triangles()
        vertices += len(mesh.vertices)
        for tri in mesh.loop_triangles:
            triangles += 1
            area_total += tri.area
            invalid += int(tri.area < 1e-10 or any(not math.isfinite(n) for index in tri.vertices for n in mesh.vertices[index].co))
            material = mesh.materials[tri.material_index]
            has_image = material.use_nodes and any(node.type == "TEX_IMAGE" and node.image
                for node in material.node_tree.nodes)
            uv = mesh.uv_layers.active
            if uv and has_image:
                a, b, c = [uv.data[i].uv for i in tri.loops]
                area = abs((b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x))
                if area > 1e-10 and all(0 <= v <= 1 for point in (a, b, c) for v in point):
                    textured += 1
                    area_textured += tri.area
    samples = {}
    for clip in CLIPS:
        samples[clip] = []
        for i in range(17):
            set_clip(objects, clip, i / 16)
            samples[clip].append(bounds(meshes))
    widths = [m[1][0] - m[0][0] for v in samples.values() for m in v]
    ground = [m[0][2] for v in samples.values() for m in v]
    dims = atlas_dimensions(glb, source)
    clips = {}
    for clip in source.get("animations", []):
        accessors = [source["accessors"][sampler["input"]] for sampler in clip["samplers"]]
        clips[clip["name"]] = {"channels": len(clip["channels"]),
            "seconds": round(max(a["max"][0] for a in accessors) - min(a["min"][0] for a in accessors), 5)}
    technical = {
        "glb_sha256": hashlib.sha256(glb.read_bytes()).hexdigest(), "glb_bytes": glb.stat().st_size,
        "native_axes": "+Y up, -Z forward", "triangles": triangles, "vertices": vertices,
        "degenerate_or_nonfinite_triangles": invalid, "uv_image_triangles": textured,
        "uv_image_surface_coverage": round(area_textured / area_total, 6),
        "atlas_dimensions": dims, "embedded_images": len(source.get("images", [])),
        "skin_count": len(source.get("skins", [])), "node_count": len(source.get("nodes", [])),
        "clips": clips, "reimported_pose_bounds_blender_z_up": samples,
        "sampled_ground_error_m": max(abs(m) for m in ground),
        "sampled_max_side_width_m": round(max(widths), 5),
    }
    print("WARDEN INSPECTION", {k: v for k, v in technical.items() if k != "reimported_pose_bounds_blender_z_up"}, flush=True)
    (out / "inspection.json").write_text(json.dumps(technical, indent=2) + "\n", encoding="utf-8")
    assert .98 <= area_textured / area_total <= 1.00001, "Texture coverage below contract"
    assert invalid == 0 and 1200 <= triangles <= 4096, "Triangle or validity contract failed"
    assert len(source["meshes"]) <= 64, "Rigid export part budget failed"
    assert not source.get("skins") and dims == [(1024, 1024)], "Expected one original rigid atlas"
    assert set(clips) == set(CLIPS), "Expected idle and walk"
    assert max(abs(m) for m in ground) <= .008, "Foot planted height is outside tolerance"
    assert 1.69 <= samples["idle"][0][1][2] <= 1.88 and max(widths) <= .78, "Actor envelope outside contract"
    camera = studio()
    clay = bpy.data.materials.new("Neutral clay")
    clay.use_nodes = True
    clay.node_tree.nodes.get("Principled BSDF").inputs["Base Color"].default_value = (.38, .37, .36, 1)
    views = [
        ("front", "idle", 0, (0, 4, 1.59), (0, 0, .91), 2.04),
        ("rear", "idle", .25, (1.26, -4, 1.64), (0, 0, .91), 2.04),
        ("detail", "idle", .2, (-2, 3.2, 2.13), (0, .0, 1.36), 1.09),
        ("walk-contact", "walk", .0, (3.8, 2.2, 1.43), (0, 0, .90), 2.04),
        ("walk-swing", "walk", .25, (3.8, 2.2, 1.43), (0, 0, .90), 2.04),
        ("clay", "walk", .64, (2.6, 3.2, 1.58), (0, 0, .91), 2.04),
    ]
    for name, clip, phase, loc, center, scale in views:
        set_clip(objects, clip, phase)
        camera_at(camera, center, loc, scale)
        if name == "clay":
            for obj in meshes:
                for slot in obj.material_slots:
                    slot.material = clay
        bpy.context.scene.render.filepath = str(out / (name + ".png"))
        bpy.ops.render.render(write_still=True)
    technical["render_sha256"] = {name: hashlib.sha256((out / (name + ".png")).read_bytes()).hexdigest()
                                  for name, *_ in views}
    (out / "inspection.json").write_text(json.dumps(technical, indent=2) + "\n", encoding="utf-8")


def main():
    root = Path(__file__).resolve().parents[1]
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, default=root / "build/candidates/actor-warden")
    parser.add_argument("--inspect", action="store_true")
    options = parser.parse_args(sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else [])
    out = options.output.resolve()
    out.mkdir(parents=True, exist_ok=True)
    if options.inspect:
        inspect(out)
    else:
        author(out)


if __name__ == "__main__":
    main()
