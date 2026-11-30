"""Author city street landmarks and clutter with original materials."""
import hashlib
import json
import math
import random
import sys
from pathlib import Path

import bpy

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
from inspect_structure_quality import inspect
from production_materials import atlas_export
from structure_art import box, render_export, reset

OUTPUT = ROOT / "build/candidates/city-street-kit"
PREVIEWS = ROOT / "previews/city-sections/street-kit"

COLORS = {
    "cream enamel": ((.58, .57, .45), .47), "faded teal": ((.075, .29, .25), .67),
    "signal red": ((.44, .057, .032), .66), "black rubber": ((.032, .034, .031), .87),
    "old steel": ((.22, .23, .21), .52), "meter glass": ((.19, .27, .23), .19),
    "brushed aluminum": ((.34, .36, .34), .57), "mortar": ((.29, .29, .25), .95),
    "cream canvas": ((.51, .43, .29), .91), "rust canvas": ((.34, .065, .039), .93),
    "dead ink": ((.055, .052, .045), .96), "print ochre": ((.37, .22, .065), .88),
    "newsprint": ((.54, .47, .34), .96), "cardboard": ((.25, .15, .065), .97),
    "grass green": ((.098, .152, .09), .94),
}


def material(name):
    color, roughness = COLORS[name]
    mat = bpy.data.materials.new(name)
    mat.use_nodes = True
    nodes = mat.node_tree.nodes
    links = mat.node_tree.links
    shader = nodes.get("Principled BSDF")
    shader.inputs["Roughness"].default_value = roughness
    coords = nodes.new("ShaderNodeTexCoord")
    noise = nodes.new("ShaderNodeTexNoise")
    noise.inputs["Scale"].default_value = 47
    noise.inputs["Detail"].default_value = 3
    links.new(coords.outputs["Object"], noise.inputs["Vector"])
    shade = nodes.new("ShaderNodeValToRGB")
    for stop, factor in zip(shade.color_ramp.elements, (.76, 1.18)):
        stop.color = (*[min(1, channel * factor) for channel in color], 1)
    links.new(noise.outputs["Fac"], shade.inputs["Fac"])
    links.new(shade.outputs["Color"], shader.inputs["Base Color"])
    return mat


def block(name, loc, bounds, finish, radius=.015, yaw=0):
    return box(name, loc, bounds, finish, rot=(0, 0, yaw), bevel=radius)


def pipe(name, points, finish, radius, curved=False):
    data = bpy.data.curves.new(name, "CURVE")
    data.dimensions = "3D"
    data.bevel_depth = radius
    data.bevel_resolution = 2
    data.use_fill_caps = True
    if curved:
        spline = data.splines.new("BEZIER")
        spline.bezier_points.add(len(points) - 1)
        for p, pos in zip(spline.bezier_points, points):
            p.co = pos
            p.handle_left_type = p.handle_right_type = "AUTO"
    else:
        spline = data.splines.new("POLY")
        spline.points.add(len(points) - 1)
        for p, pos in zip(spline.points, points):
            p.co = (*pos, 1.0)
    obj = bpy.data.objects.new(name, data)
    bpy.context.collection.objects.link(obj)
    obj.data.materials.append(finish)
    bpy.ops.object.select_all(action="DESELECT")
    obj.select_set(True)
    bpy.context.view_layer.objects.active = obj
    bpy.ops.object.convert(target="MESH")


def text(name, caption, loc, size, finish, vertical=True):
    data = bpy.data.curves.new(name, "FONT")
    data.body = caption
    data.align_x = "CENTER"
    data.align_y = "CENTER"
    data.size = size
    data.extrude = .002
    obj = bpy.data.objects.new(name, data)
    bpy.context.collection.objects.link(obj)
    obj.location = loc
    if vertical:
        obj.rotation_euler = (math.pi / 2, 0, math.pi)
    data.materials.append(finish)
    bpy.ops.object.select_all(action="DESELECT")
    obj.select_set(True)
    bpy.context.view_layer.objects.active = obj
    bpy.ops.object.convert(target="MESH")


def cylinder(name, loc, radius, height, mat, sides=20):
    bpy.ops.mesh.primitive_cylinder_add(vertices=sides, radius=radius, depth=height, location=loc)
    o = bpy.context.object
    o.name = name
    o.data.materials.append(mat)
    return o


def pump(m):
    block("Anchor plinth", (0, 0, .045), (.64, .47, .09), m["mortar"])
    block("Machine cabinet", (0, 0, .65), (.52, .36, 1.20), m["faded teal"], .04)
    block("Service panel", (0, .184, .49), (.40, .018, .65), m["faded teal"])
    block("Head casting", (0, 0, 1.30), (.58, .42, .45), m["cream enamel"], .035)
    block("Red top cover", (0, 0, 1.526), (.60, .43, .065), m["signal red"], .025)
    block("Meter gasket", (0, .215, 1.354), (.38, .019, .18), m["old steel"])
    block("Meter face", (0, .226, 1.356), (.335, .009, .135), m["meter glass"])
    text("Meter readout", "0.00", (0, .234, 1.361), .10, m["cream enamel"])
    block("Octane badge", (0, .221, 1.196), (.15, .013, .065), m["signal red"])
    text("Octane badge letters", "87", (0, .233, 1.196), .044, m["cream enamel"])
    block("Hose outlet boss", (.266, -.07, .92), (.08, .10, .10), m["old steel"])
    block("Nozzle hanger", (.302, .075, 1.15), (.09, .11, .10), m["old steel"])
    pipe("Hose", [(.302, -.07, .92), (.421, -.08, .74), (.446, -.03, .22),
                  (.398, .09, .26), (.353, .108, .66), (.340, .106, 1.01)],
         m["black rubber"], .019, curved=True)
    pipe("Hanging nozzle", [(.340, .106, 1.01), (.329, .100, 1.16),
                           (.330, .076, 1.22), (.302, .040, 1.24)], m["old steel"], .031)
    block("Nozzle grip", (.335, .106, 1.105), (.063, .061, .105), m["black rubber"])


def canopy(m):
    for x in (-1.31, 1.31):
        for y in (-1.31, 1.31):
            block("Column footing", (x, y, .072), (.34, .34, .144), m["mortar"])
            block("Steel column", (x, y, 1.33), (.18, .18, 2.53), m["old steel"])
    block("Opaque roof slab", (0, 0, 2.79), (2.98, 2.98, .42), m["cream enamel"], .015)
    for y in (-1.483, 1.483):
        block("Fascia stripe", (0, y, 2.765), (2.89, .028, .075), m["signal red"], .003)
    for x in (-1.483, 1.483):
        block("Side fascia stripe", (x, 0, 2.765), (.028, 2.89, .075), m["signal red"], .003)
    block("Forecourt brand board", (0, 1.494, 2.885), (1.02, .017, .178), m["faded teal"])
    text("Forecourt lettering", "FUEL", (0, 1.507, 2.888), .141, m["cream enamel"])
    for x in (-.6, .6):
        block("Canopy utility light", (x, 0, 2.57), (.42, .18, .06), m["old steel"])
        block("Light diffuser", (x, 0, 2.531), (.37, .13, .025), m["cream enamel"])


def diner(m):
    block("Mount plate", (0, .051, .247), (2.55, .10, .46), m["old steel"], .022)
    block("Enamel sign front", (0, .112, .246), (2.45, .043, .390), m["faded teal"], .02)
    for z in (.088, .402):
        block("Painted edge band", (0, .135, z), (2.38, .009, .035), m["signal red"], .004)
    text("Diner raised lettering", "DINER", (0, .143, .249), .316, m["cream enamel"])


def awning(m):
    for x in (-1.39, 1.39):
        pipe("Wall bracket", [(x, .015, .03), (x, .015, .51),
                             (x, .845, .21), (x, .015, .03)], m["old steel"], .021)
    pipe("Front tension rod", [(-1.41, .845, .21), (1.41, .845, .21)], m["old steel"], .019)
    for i in range(9):
        x = (i - 4) * .311
        mat = m["rust canvas" if i % 2 == 0 else "cream canvas"]
        surface = bpy.data.meshes.new("Tensioned fabric profile")
        points = [(x-.1555,.023,.528), (x+.1555,.023,.528), (x+.1555,.487,.378),
                  (x-.1555,.487,.378), (x+.1555,.854,.247), (x-.1555,.854,.247),
                  (x+.1555,.856,.153), (x-.1555,.856,.153)]
        surface.from_pydata(points, [], [(0,1,2,3),(3,2,4,5),(5,4,6,7)])
        surface.update()
        obj = bpy.data.objects.new("Sewn canvas panel", surface)
        bpy.context.collection.objects.link(obj)
        obj.data.materials.append(mat)


def bin_asset(m):
    cylinder("Bin base", (0, 0, .050), .197, .10, m["old steel"])
    cylinder("Steel bin body", (0, 0, .350), .209, .61, m["faded teal"])
    for i in range(12):
        angle = i * math.tau / 12
        block("Formed rib", (.203*math.cos(angle), .203*math.sin(angle), .35),
              (.026, .031, .56), m["old steel"], .005, angle)
    cylinder("Top lip", (0, 0, .653), .221, .037, m["old steel"])
    cylinder("Recessed black lining", (0, 0, .638), .178, .010, m["black rubber"])
    pipe("Lid handle", [(-.09, 0, .658), (-.075, 0, .693), (.075, 0, .693), (.09, 0, .658)],
         m["old steel"], .012)


def advertising(m):
    for i in range(9):
        block("Stacked broadsheet", (-.08 + (i % 3) * .012, 0, .006 + i * .012),
              (.43, .31, .012), m["newsprint"], .002, (i % 3 - 1) * .051)
    block("Poster foreground", (.24, .04, .007), (.32, .36, .014), m["print ochre"], .002)
    block("Food advertisement ink block", (.245, .096, .015), (.21, .15, .003), m["signal red"], .001)
    text("Poster headline", "HOT\nFOOD", (.245, .092, .017), .072, m["cream enamel"], vertical=False)
    for row in range(3):
        block("Poster fine print", (.245,-.033 - .019*row,.015), (.18 - .021*row,.004,.003), m["dead ink"], 0)
    block("Headline band", (-.056, .039, .110), (.37, .076, .004), m["signal red"], .001)
    text("Screen-printed broadsheet headline", "DAILY NEWS", (-.057, .040, .113),
         .051, m["cream enamel"], vertical=False)
    for row in range(4):
        for col in (-.147, .025):
            block("Print column", (col, -.016 - row * .020, .109),
                  (.126 - row * .009, .004, .003), m["dead ink"], 0)


def litter(m):
    rng = random.Random(139)
    block("Collapsed cardboard tray", (-.12, .01, .0235), (.45, .33, .047),
          m["cardboard"], .009, .17)
    for i in range(9):
        x, y = rng.uniform(-.38, .38), rng.uniform(-.28, .28)
        z = .053 if -.22 < x < -.023 and -.065 < y < .08 else .006
        dims = (.12 + rng.random() * .15, .07 + rng.random() * .09, .012)
        block("Scrap paper", (x, y, z), dims,
              m["newsprint" if i % 3 != 0 else "cardboard"], .003, rng.random() * math.tau)
    for x, y, z, angle, mat in [(.24,-.12,.033,.7,"signal red"),(-.31,.18,.033,-.4,"faded teal")]:
        pipe("Discarded can", [(x-.055*math.cos(angle), y-.055*math.sin(angle),z),
                              (x+.055*math.cos(angle), y+.055*math.sin(angle),z)],
             m[mat], .033)
        pipe("Can pull-tab rim", [(x-.056*math.cos(angle), y-.056*math.sin(angle),z),
                                (x-.054*math.cos(angle), y-.054*math.sin(angle),z)],
             m["brushed aluminum"], .033)


SPECS = {
    "fuel-pump": (pump, [[-.34,-.25,0],[.50,.25,1.59]], "floor", "fuel-stop"),
    "fuel-canopy": (canopy, [[-1.51,-1.51,0],[1.51,1.52,3.01]], "floor", "fuel-stop"),
    "diner-sign": (diner, [[-1.28,0,0],[1.28,.16,.49]], "facade", "restaurant"),
    "striped-awning": (awning, [[-1.43,-.01,0],[1.43,.87,.53]], "facade", "restaurant"),
    "park-bin": (bin_asset, [[-.23,-.23,0],[.23,.23,.72]], "floor", "street"),
    "advertising-pile": (advertising, [[-.34,-.23,0],[.43,.28,.14]], "floor", "street"),
    "street-litter": (litter, [[-.55,-.45,0],[.55,.45,.11]], "floor", "street"),
}


def write(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8")


def ground_anchor():
    return {"id": "base", "position": [0,0,0], "normal": [0,0,-1],
            "tangent": [1,0,0], "family": "surface"}


def facade_anchor():
    return {"id": "wall", "position": [0,0,0], "normal": [0,-1,0],
            "tangent": [1,0,0], "family": "wall-surface"}


def main(args):
    for role, (builder, bounds, mount, use) in SPECS.items():
        if args and role not in args:
            continue
        reset()
        builder({name: material(name) for name in COLORS})
        ident = "city-street-" + role
        folder = OUTPUT / ident
        anchors = [ground_anchor() if mount == "floor" else facade_anchor()]
        path, _, _ = atlas_export(ident, folder, anchors, 1024)
        row = {"id": ident, "path": path.relative_to(ROOT).as_posix(), "role": role,
               "use": use, "mount": mount, "anchors": anchors, "plot_id": "plot-5",
               "local_bounds_z_up": bounds, "organic": False, "category": "snap-component",
               "placement_kind": "snap-component", "isolated_atlas_cells": True,
               "art_source": "Original geometry and procedural textures",
               "sha256": hashlib.sha256(path.read_bytes()).hexdigest()}
        write(folder / "authored-contract.json", row)
        render_export(path, PREVIEWS / ident, resolution=(700, 625), front_positive_y=True)
        print("CITY_STREET_ASSET", ident, flush=True)

    records = [json.loads(path.read_text(encoding="utf-8")) for path in
               sorted(OUTPUT.glob("*/authored-contract.json"))]
    write(ROOT / "data/city-street-kit.json", {"schema_version": 1, "parts": records})
    write(ROOT / "data/city-street-contracts.json", {row["id"]: row for row in records})
    baseline = json.loads((ROOT / "reports/city-section-inspection.json").read_text(encoding="utf-8"))
    output = [row for row in baseline if row["category"].startswith("reference-")]
    for row in records:
        entry = {**row, "path": str(ROOT / row["path"])}
        entry.pop("sha256")
        output.append(inspect(entry))
    write(ROOT / "reports/city-street-inspection.json", output)


if __name__ == "__main__":
    main(sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else [])
