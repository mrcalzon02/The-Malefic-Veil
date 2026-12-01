"""Author closed knotted bags and a ripped street sack with a real opening."""
import json
import math
import sys
from pathlib import Path

import bpy

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
from inspect_structure_quality import inspect
from production_materials import atlas_export
from structure_art import render_export, reset

OUT = ROOT / "build/candidates/city-garbage-bags"
PREVIEWS = ROOT / "previews/city-sections/garbage-bags"
SIDES = 64

# Each ring is Z, half-width, half-depth, centre X/Y and fold amplitude in metres.
UPRIGHT = (
    (0, .150, .116, 0, 0, .010), (.018, .237, .181, 0, 0, .013),
    (.065, .272, .199, -.012, .004, .017), (.114, .303, .221, -.016, .007, .016),
    (.181, .306, .230, -.019, .010, .018), (.254, .284, .225, -.014, .014, .016),
    (.326, .280, .212, -.004, .015, .019), (.407, .248, .190, .012, .014, .021),
    (.466, .190, .153, .031, .014, .022), (.508, .130, .108, .038, .010, .022),
    (.547, .080, .073, .054, .007, .021), (.572, .040, .046, .062, .006, .013),
    (.586, .045, .050, .061, .006, .010), (.604, .067, .056, .059, .006, .012),
    (.623, .067, .043, .051, .015, .016), (.650, .042, .030, .044, .026, .011),
)
SLUMPED = (
    (0, .205, .119, 0, 0, .012), (.014, .289, .168, -.010, .003, .014),
    (.053, .323, .214, -.016, .012, .020), (.102, .332, .231, -.014, .025, .026),
    (.162, .312, .237, .010, .036, .024), (.220, .286, .213, .037, .047, .028),
    (.256, .244, .189, .070, .048, .028), (.295, .205, .149, .118, .050, .027),
    (.320, .158, .105, .165, .050, .023), (.339, .098, .071, .221, .041, .021),
    (.348, .046, .046, .262, .042, .013), (.357, .039, .042, .281, .043, .009),
    (.369, .061, .053, .295, .045, .016), (.387, .072, .044, .315, .046, .014),
    (.411, .045, .025, .330, .044, .013),
)
SPLIT = (
    (0, .238, .139, 0, 0, .014), (.015, .319, .198, -.013, 0, .016),
    (.047, .364, .233, -.010, -.004, .026), (.090, .378, .271, .002, .001, .030),
    (.146, .358, .267, .023, .011, .027), (.210, .324, .244, .042, .033, .024),
    (.259, .290, .219, .077, .054, .028), (.312, .234, .180, .115, .065, .028),
    (.363, .191, .148, .140, .075, .024), (.399, .138, .107, .165, .072, .021),
    (.422, .074, .065, .200, .073, .016), (.439, .045, .049, .217, .080, .011),
    (.459, .063, .059, .221, .084, .014), (.487, .039, .026, .236, .088, .013),
)

SPECS = {
    "upright": (UPRIGHT, (.026, .029, .039), .30, [[-.39,-.30,0],[.37,.31,.69]]),
    "slumped": (SLUMPED, (.024, .043, .035), 2.30, [[-.40,-.25,0],[.43,.32,.45]]),
    "split": (SPLIT, (.034, .032, .025), 4.40, [[-.45,-.57,0],[.46,.35,.54]]),
}


def plastic(name, pigment, paper=False):
    mat = bpy.data.materials.new(name)
    mat.use_nodes = True
    nodes, links = mat.node_tree.nodes, mat.node_tree.links
    shader = nodes.get("Principled BSDF")
    woodcut = nodes.new("ShaderNodeTexNoise")
    woodcut.inputs["Scale"].default_value = 18
    woodcut.inputs["Detail"].default_value = 2.6
    coords = nodes.new("ShaderNodeTexCoord")
    links.new(coords.outputs["Object"], woodcut.inputs["Vector"])
    palette = nodes.new("ShaderNodeValToRGB")
    palette.color_ramp.elements[0].position = .28
    palette.color_ramp.elements[0].color = (*(x * .60 for x in pigment), 1)
    palette.color_ramp.elements[1].position = .77
    palette.color_ramp.elements[1].color = (*(x * 1.55 for x in pigment), 1)
    links.new(woodcut.outputs["Fac"], palette.inputs[0])
    links.new(palette.outputs["Color"], shader.inputs["Base Color"])
    roughness = nodes.new("ShaderNodeMapRange")
    roughness.inputs["To Min"].default_value = .74 if paper else .32
    roughness.inputs["To Max"].default_value = .94 if paper else .68
    links.new(woodcut.outputs["Fac"], roughness.inputs["Value"])
    links.new(roughness.outputs[0], shader.inputs["Roughness"])
    detail = nodes.new("ShaderNodeTexNoise")
    detail.inputs["Scale"].default_value = 275
    detail.inputs["Detail"].default_value = 2
    links.new(coords.outputs["Object"], detail.inputs["Vector"])
    bump = nodes.new("ShaderNodeBump")
    bump.inputs["Distance"].default_value = .0007 if paper else .0018
    bump.inputs["Strength"].default_value = .29
    links.new(detail.outputs["Fac"], bump.inputs["Height"])
    links.new(bump.outputs["Normal"], shader.inputs["Normal"])
    return mat


def omitted_face(level, segment):
    # Position the jagged tear low on the front. The missing faces create the
    # aperture, leaving a continuous folded film around its perimeter.
    cuts = {2: range(46, 50), 3: range(43, 54), 4: range(41, 55),
            5: range(42, 56), 6: range(44, 54), 7: range(47, 51)}
    return segment in cuts.get(level, ())


def bag_shell(profile, phase, pigment, torn):
    verts = []
    height = profile[-1][0]
    for index, (z, rx, ry, cx, cy, folds) in enumerate(profile):
        stage = z / height
        for side in range(SIDES):
            t = math.tau * side / SIDES
            lobe = math.sin(3*t + phase - stage*1.7) * .49 + math.cos(5*t - stage*2.3) * .30
            gather = abs(math.sin(5*t + .82*stage + phase)) ** 7
            wrinkles = math.sin(10*t + 6.0*stage + phase + .49*math.sin(t*3))* .20
            delta = folds * (lobe + wrinkles + (gather - .32)*(.53 + stage*.7))
            shift = .018 * math.sin(t*2 + phase) * math.sin(math.pi*stage)
            if index < 2:
                shift = 0
            # The torn lip puckers toward the ground and curls out near the gap.
            edge = 0
            if torn and 2 <= index <= 8 and 39 <= side <= 57:
                edge = .016 * math.sin((side - 39) / 18 * math.pi)
                shift -= edge * .44
            twist = t + .018 * math.sin(stage*11 + t*3)
            verts.append((cx + (rx + delta + edge) * math.cos(twist),
                          cy + (ry + delta + edge) * math.sin(twist), z + shift))
    faces = []
    for level in range(len(profile)-1):
        for side in range(SIDES):
            following = (side + 1) % SIDES
            quad = (level*SIDES + side, level*SIDES + following,
                    (level+1)*SIDES + following, (level+1)*SIDES + side)
            if not torn or not omitted_face(level, side):
                faces.append(quad)
            elif not omitted_face(level, (side - 1) % SIDES) and level % 2:
                faces.append((quad[0], quad[2], quad[3]))
            elif not omitted_face(level, following) and level % 2 == 0:
                faces.append((quad[0], quad[1], quad[2]))
    faces.append(tuple(reversed(range(SIDES))))
    last = (len(profile) - 1)*SIDES
    faces.append(tuple(range(last, last + SIDES)))
    me = bpy.data.meshes.new("Folded refuse film")
    me.from_pydata(verts, [], faces)
    me.update()
    ob = bpy.data.objects.new("Garbage Bag Shell", me)
    bpy.context.collection.objects.link(ob)
    me.materials.append(plastic("Bag film", pigment))
    for face in me.polygons:
        face.use_smooth = len(face.vertices) == 4
    bpy.context.view_layer.objects.active = ob
    ob.select_set(True)
    if torn:
        wall = ob.modifiers.new("Film thickness and visible torn rim", "SOLIDIFY")
        wall.thickness = .0035
        wall.offset = -1
        bpy.ops.object.modifier_apply(modifier=wall.name)
    return ob


def scrap(ident, points, tint):
    mesh = bpy.data.meshes.new(ident)
    mesh.from_pydata(points, [], [(0,1,4,3), (1,2,5,4)])
    obj = bpy.data.objects.new(ident, mesh)
    bpy.context.collection.objects.link(obj)
    mesh.update()
    mesh.materials.append(plastic(ident, tint, paper=True))
    bpy.ops.object.select_all(action="DESELECT")
    obj.select_set(True)
    bpy.context.view_layer.objects.active = obj
    modifier = obj.modifiers.new("Paper edge", "SOLIDIFY")
    modifier.thickness = .0018
    modifier.offset = 1
    bpy.ops.object.modifier_apply(modifier=modifier.name)


def spill():
    scrap("Folded carton half", [(-.235,-.432,.006),(-.109,-.455,.034),(.005,-.438,.0018),
                                  (-.217,-.276,.002),(-.114,-.261,.033),(-.002,-.270,.007)],
          (.28,.143,.083))
    scrap("Wet takeout wrapper", [(0,-.453,.0018),(.095,-.476,.013),(.174,-.471,.0018),
                                    (.014,-.329,.004),(.103,-.342,.022),(.181,-.348,.007)],
          (.43,.38,.30))
    scrap("Creased packet under split", [(-.112,-.329,.007),(-.049,-.311,.027),(.029,-.337,.008),
                                          (-.087,-.177,.083),(-.051,-.165,.098),(.054,-.185,.072)],
          (.18,.21,.12))

    scrap("Soiled flap inside the mouth", [(-.157,-.220,.020),(-.061,-.205,.065),(.037,-.184,.018),
                                           (-.174,-.081,.081),(-.074,-.033,.158),(.035,-.046,.080)],
          (.28,.226,.132))
    scrap("Crumpled flyer inside bag", [(.023,-.200,.029),(.127,-.181,.086),(.218,-.168,.031),
                                         (.048,-.078,.095),(.117,-.039,.153),(.213,-.042,.078)],
          (.39,.344,.265))


def save(path, records):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(records, indent=2) + "\n", encoding="utf-8")


def main(selected):
    for variant, (profile, pigment, phase, bounds) in SPECS.items():
        if selected and variant not in selected:
            continue
        reset()
        bag_shell(profile, phase, pigment, variant == "split")
        if variant == "split":
            spill()
        ident = "city-garbage-bag-" + variant
        anchor = {"id": "ground", "position": [0,0,0], "normal": [0,0,-1],
                  "tangent": [1,0,0], "family": "surface"}
        folder = OUT / ident
        model, meshes, _ = atlas_export(ident, folder, [anchor], 1024, bake_normal=True)
        record = {"id": ident, "path": model.relative_to(ROOT).as_posix(), "role": "garbage-bag",
                  "variant": variant, "mount": "floor", "use": "street", "category": "snap-component",
                  "placement_kind": "snap-component", "local_bounds_z_up": bounds, "plot_id": "plot-5",
                  "isolated_atlas_cells": True, "organic": False, "anchors": [anchor],
                  "intentional_separate_meshes": [obj.name for obj in meshes], "gameplay_state": "candidate"}
        save(folder / "authored-contract.json", record)
        render_export(model, PREVIEWS / ident)
        print("CITY_GARBAGE_BAG", ident, flush=True)
    all_parts = [json.loads(p.read_text(encoding="utf-8")) for p in
                 sorted(OUT.glob("*/authored-contract.json"))]
    save(ROOT / "data/city-garbage-bags.json", {"schema_version": 1, "parts": all_parts})
    save(ROOT / "data/city-garbage-bag-contracts.json", {entry["id"]: entry for entry in all_parts})
    calibration = json.loads((ROOT / "reports/city-section-inspection.json").read_text(encoding="utf-8"))
    records = [row for row in calibration if row["category"].startswith("reference-")]
    records += [inspect({**row, "path": str(ROOT / row["path"])}) for row in all_parts]
    save(ROOT / "reports/city-garbage-bag-inspection.json", records)


if __name__ == "__main__":
    main(sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else [])
