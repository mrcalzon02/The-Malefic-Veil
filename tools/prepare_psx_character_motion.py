"""Author local-only weighted idle and walk for the selected PSX player cast.

Run Blender 5 in background from the checkout:
  blender -b --factory-startup --python tools/prepare_psx_character_motion.py
  blender -b --factory-startup --python tools/prepare_psx_character_motion.py -- --character stitcher
Pass --inspect after -- to inspect and render the already exported character.
The packed source, converted GLB, and reimported previews stay in separate
private build/candidates folders. This script contains no source art.
"""
import argparse
from dataclasses import dataclass
import hashlib
import json
import math
from pathlib import Path
import struct
import sys
import tempfile
from zipfile import ZipFile

import bpy
from mathutils import Matrix, Quaternion, Vector

sys.path.insert(0, str(Path(__file__).resolve().parent))
from prepare_psx_characters import ARCHIVE_SHA, CAST, PREFIX, SOURCE


FPS = 30
CLIPS = {"idle": 60, "walk": 27}
STRIDE_METRES = .96
BONE_PREFIX = "mixamorig:"
MOTION_JOINTS = (
    "Hips", "Spine1", "Spine2", "Head", "LeftArm", "LeftForeArm", "RightArm", "RightForeArm",
    "LeftUpLeg", "LeftLeg", "LeftFoot", "RightUpLeg", "RightLeg", "RightFoot",
)
ROOT = Path(__file__).resolve().parents[1]


@dataclass(frozen=True)
class Character:
    id: str
    rig_name: str
    atlas_label: str
    vertices: int
    triangles: int
    walk_spine_pitch: float = -.022
    walk_arm_swing: float = .29
    walk_elbow_flex: float = .06
    arm_adduction: float = 0.


CHARACTERS = {
    "warden": Character("psx-unraveled-warden", "Police17_SelectedRig", "Police 17 original atlas", 451, 896),
    "stitcher": Character(
        "psx-unraveled-medic", "Doctor23_SelectedRig", "Doctor 23 original atlas", 604, 1208,
        walk_spine_pitch=-.035, walk_arm_swing=.20, walk_elbow_flex=.09, arm_adduction=.28),
    "confessor": Character("psx-penitent-confessor", "Killer03_SelectedRig", "Killer 03 original atlas", 480, 956),
}


def sha(data):
    return hashlib.sha256(data).hexdigest()


def checkpoint():
    bpy.context.view_layer.update()


def worlds(obj, evaluated=False):
    if evaluated:
        obj = obj.evaluated_get(bpy.context.evaluated_depsgraph_get())
    return [obj.matrix_world @ vertex.co for vertex in obj.data.vertices]


def ground_origin(points):
    floor = min(p.z for p in points)
    feet = [p for p in points if p.z < floor + .11]
    return Vector(((min(p.x for p in feet) + max(p.x for p in feet)) * .5,
        (min(p.y for p in feet) + max(p.y for p in feet)) * .5, floor))


def import_fbx(path):
    bpy.ops.wm.read_factory_settings(use_empty=True)
    bpy.ops.import_scene.fbx(filepath=str(path), use_anim=False, use_image_search=False)
    mesh, = [o for o in bpy.context.scene.objects if o.type == "MESH"]
    if not mesh.data.uv_layers.active:
        raise ValueError("The selected character is missing its source UV map")
    mesh.data.calc_loop_triangles()
    return mesh


def original_uvs(mesh):
    return [tuple(loop.uv) for loop in mesh.data.uv_layers.active.data]


def align_existing_rig(rig_path, no_rig_path, selected):
    original = import_fbx(no_rig_path)
    reference = worlds(original)
    uv_reference = original_uvs(original)
    mesh = import_fbx(rig_path)
    arm, = [o for o in bpy.context.scene.objects if o.type == "ARMATURE"]
    if len(mesh.data.vertices) != selected.vertices or len(mesh.data.loop_triangles) != selected.triangles or len(arm.data.bones) != 33:
        raise ValueError("The source differs from the selected character contract")
    if len(reference) != len(mesh.data.vertices) or uv_reference != original_uvs(mesh):
        raise ValueError("The weighted source changed the selected mesh or UV order")
    source_error = max((a - b).length for a, b in zip(reference, worlds(mesh)))
    if source_error > .000001:
        raise ValueError("The weighted source changed the selected bind silhouette")
    modifiers = [m for m in mesh.modifiers if m.type == "ARMATURE" and m.object == arm]
    if len(modifiers) != 1:
        raise ValueError("The selected source needs its existing weighted deformation")
    for bone in arm.pose.bones:
        bone.rotation_mode = "QUATERNION"
        bone.matrix_basis = Matrix.Identity(4)
    arm.animation_data_clear()
    arm.data.pose_position = "POSE"
    checkpoint()
    original_arm_basis = arm.matrix_world.copy()
    original_mesh_basis = mesh.matrix_world.copy()
    turn = Matrix.Rotation(math.pi / 2, 4, "Z")
    normalized = turn @ Matrix.Translation(-ground_origin(reference))
    # The import carries an FBX pose offset even when animation is disabled.
    # The original bind, restored above, aligns the skeleton and mesh at +X.
    # Normalize both to Blender +Y / glTF -Z without moving relative bind vertices.
    arm.matrix_world = normalized @ original_arm_basis
    checkpoint()
    mesh.matrix_world = normalized @ original_mesh_basis
    checkpoint()
    aligned = [normalized @ p for p in reference]
    aligned_error = max((a - b).length for a, b in zip(aligned, worlds(mesh, evaluated=True)))
    if aligned_error > .00001:
        raise ValueError(f"Aligning the original armature changed bind geometry by {aligned_error:.5g} m")
    toes = ["LeftFoot", "LeftToeBase", "RightFoot", "RightToeBase"]
    landmarks = {key: arm.matrix_world @ arm.pose.bones[BONE_PREFIX + key].head for key in toes}
    if min(landmarks[side + "ToeBase"].y - landmarks[side + "Foot"].y for side in ("Left", "Right")) < .10:
        raise ValueError("Skeleton toes must point in the same direction as the selected body")
    extras = [sorted((g.weight for g in vertex.groups), reverse=True)[4:]
              for vertex in mesh.data.vertices if len(vertex.groups) > 4]
    max_extra = max((max(tail) for tail in extras if tail), default=0.)
    arm.name = selected.rig_name
    mesh.name = selected.id
    return arm, mesh, {"source_to_static_vertex_error_m": source_error,
        "normalized_bind_vertex_error_m": aligned_error, "largest_extra_source_weight": max_extra}


def retain_atlas(mesh, atlas_path, selected):
    image = bpy.data.images.load(str(atlas_path), check_existing=False)
    if tuple(image.size) != (512, 512):
        raise ValueError("Unexpected selected character atlas")
    image.name = atlas_path.stem
    image.pack()
    material = bpy.data.materials.new(selected.atlas_label)
    material.use_nodes = True
    nodes = material.node_tree.nodes
    bsdf = nodes.get("Principled BSDF")
    bsdf.inputs["Roughness"].default_value = .90
    atlas = nodes.new("ShaderNodeTexImage")
    atlas.image = image
    atlas.interpolation = "Closest"
    material.node_tree.links.new(atlas.outputs["Color"], bsdf.inputs["Base Color"])
    mesh.data.materials.clear()
    mesh.data.materials.append(material)


class MotionRig:
    def __init__(self, arm, character):
        self.arm = arm
        self.character = character
        self.inverse = arm.matrix_world.inverted()
        self.joints = {b.name.removeprefix(BONE_PREFIX): b for b in arm.pose.bones}
        self.ref = {name: self.world(name) for name in self.joints}
        self.axes = {
            side: (self.ref[side + "Leg"].translation - self.ref[side + "UpLeg"].translation,
                   self.ref[side + "Foot"].translation - self.ref[side + "Leg"].translation)
            for side in ("Left", "Right")
        }

    def world(self, name):
        return self.arm.matrix_world @ self.joints[name].matrix

    def set_world(self, name, rotation, location):
        matrix = rotation.to_matrix().to_4x4()
        matrix.translation = location
        self.joints[name].matrix = self.inverse @ matrix
        checkpoint()

    def turn(self, name, axis, radians):
        current = self.world(name)
        self.set_world(name, Quaternion(axis, radians) @ current.to_quaternion(), current.translation)

    def place_foot(self, side, ankle, toe_pitch, walking):
        hip_name, knee_name, foot_name = [side + ending for ending in ("UpLeg", "Leg", "Foot")]
        upper, lower = self.axes[side]
        l1, l2 = upper.length, lower.length
        hip = self.world(hip_name).translation
        reach = ankle - hip
        actual = reach.length
        if actual > l1 + l2 + .0005 or actual <= abs(l1 - l2):
            raise ValueError(f"{side} ankle target outside original limb length: {actual:.5f}")
        direction = reach.normalized()
        distance = min(actual, l1 + l2 - .000001)
        along = (l1 * l1 - l2 * l2 + distance * distance) / (2 * distance)
        lift = math.sqrt(max(0, l1 * l1 - along * along))
        # In idle preserve the original knee plane. In gait lead gently forwards
        # with the knees while retaining a little of the original outward angle.
        pole = upper - (upper + lower).normalized() * upper.dot((upper + lower).normalized())
        pole.normalize()
        if walking:
            pole = pole.lerp(Vector((0, 1, 0)), .72)
        pole = (pole - direction * pole.dot(direction)).normalized()
        knee = hip + direction * along + pole * lift
        upper_rotation = upper.normalized().rotation_difference((knee - hip).normalized())
        self.set_world(hip_name, upper_rotation @ self.ref[hip_name].to_quaternion(), hip)
        actual_knee = self.world(knee_name).translation
        lower_rotation = lower.normalized().rotation_difference((ankle - actual_knee).normalized())
        self.set_world(knee_name, lower_rotation @ self.ref[knee_name].to_quaternion(), actual_knee)
        actual_ankle = self.world(foot_name).translation
        self.set_world(foot_name, Quaternion((1, 0, 0), toe_pitch) @ self.ref[foot_name].to_quaternion(), actual_ankle)

    def pose(self, clip, phase):
        for joint in self.joints.values():
            joint.matrix_basis = Matrix.Identity(4)
        checkpoint()
        angle = math.tau * phase
        walking = clip == "walk"
        hip = self.ref["Hips"].translation.copy()
        hip_offset = (-.038 - .014 * math.cos(2 * angle)) if walking else (-.0035 * math.sin(math.pi * phase) ** 2)
        hip.z += hip_offset
        if walking:
            hip.x -= .014 * math.sin(angle)
        hip_turn = .037 * math.cos(angle) if walking else .008 * math.sin(angle)
        self.set_world("Hips", Quaternion((0, 0, 1), hip_turn) @ self.ref["Hips"].to_quaternion(), hip)
        self.turn("Spine1", (1, 0, 0), self.character.walk_spine_pitch if walking else .012 * math.sin(angle))
        self.turn("Spine2", (0, 0, 1), -.081 * math.cos(angle) if walking else .009 * math.sin(angle))
        self.turn("Head", (0, 0, 1), .038 * math.cos(angle) if walking else -.016 * math.sin(angle))
        for side, sign in (("Left", -1), ("Right", 1)):
            if self.character.arm_adduction:
                self.turn(side + "Arm", (0, 1, 0), sign * self.character.arm_adduction)
            swing = sign * self.character.walk_arm_swing * math.cos(angle) if walking else sign * .016 * math.sin(angle)
            self.turn(side + "Arm", (1, 0, 0), swing)
            elbow = self.character.walk_elbow_flex + max(0., swing) * .22 if walking else -.009 * math.sin(angle)
            self.turn(side + "ForeArm", (1, 0, 0), elbow)
            ankle = self.ref[side + "Foot"].translation.copy()
            toe_pitch = 0.
            if walking:
                u = (phase + (0.5 if side == "Right" else 0.)) % 1.
                step = STRIDE_METRES * .25
                if u <= .5:
                    ankle.y += step - STRIDE_METRES * u
                else:
                    swing_phase = (u - .5) * 2
                    eased = swing_phase ** 2 * (3 - 2 * swing_phase)
                    rise = math.sin(math.pi * swing_phase)
                    ankle.y += -step + 2 * step * eased
                    ankle.z += .083 * rise ** 1.55
                    toe_pitch = .13 * rise
            self.place_foot(side, ankle, toe_pitch, walking)


def animate(arm, character):
    rig = MotionRig(arm, character)
    animation = arm.animation_data_create()
    for clip, duration in CLIPS.items():
        action = bpy.data.actions.new(clip)
        animation.action = action
        previous = {}
        for index in range(duration + 1):
            rig.pose(clip, index / duration)
            for name in MOTION_JOINTS:
                joint = rig.joints[name]
                if name in previous and joint.rotation_quaternion.dot(previous[name]) < 0:
                    joint.rotation_quaternion.negate()
                previous[name] = joint.rotation_quaternion.copy()
                joint.keyframe_insert("rotation_quaternion", frame=index + 1, group=joint.name)
                joint.keyframe_insert("location", frame=index + 1, group=joint.name)
        animation.action = None
        track = animation.nla_tracks.new()
        track.name = clip
        track.strips.new(clip, 1, action)
        track.mute = True
    for joint in rig.joints.values():
        joint.matrix_basis = Matrix.Identity(4)
    checkpoint()
    return animation


def compare_four_weights(arm, mesh):
    """Compare actual evaluated skin deformations on every authored key."""
    comparison = mesh.copy()
    comparison.data = mesh.data.copy()
    bpy.context.collection.objects.link(comparison)
    comparison.name = "Transient four-weight verification"
    changed = 0
    for vertex in comparison.data.vertices:
        influences = sorted(((g.group, g.weight) for g in vertex.groups if g.weight > 0),
            key=lambda pair: pair[1], reverse=True)
        if len(influences) <= 4:
            continue
        changed += 1
        retained = sum(weight for _, weight in influences[:4])
        for group, _ in influences[4:]:
            comparison.vertex_groups[group].remove([vertex.index])
        for group, weight in influences[:4]:
            comparison.vertex_groups[group].add([vertex.index], weight / retained, "REPLACE")
    measurements = {}
    try:
        for clip, length in CLIPS.items():
            errors = []
            floor_errors = []
            for frame in range(length + 1):
                sample(arm, clip, frame / length)
                full = worlds(mesh, evaluated=True)
                truncated = worlds(comparison, evaluated=True)
                errors.append(max((a - b).length for a, b in zip(full, truncated)))
                floor_errors.append(abs(min(v.z for v in full) - min(v.z for v in truncated)))
            measurements[clip] = {"samples": len(errors), "max_vertex_error_m": max(errors),
                "max_floor_error_m": max(floor_errors)}
    finally:
        comparison_data = comparison.data
        bpy.data.objects.remove(comparison, do_unlink=True)
        bpy.data.meshes.remove(comparison_data)
    # A tenth of a millimetre is well below the floor tolerance and texture resolution.
    if any(max(m["max_vertex_error_m"], m["max_floor_error_m"]) > .0001 for m in measurements.values()):
        raise ValueError(f"Four influences visibly affect the original deformation: {measurements}")
    return {"vertices_with_discarded_influence": changed,
        "acceptance_tolerance_m": .0001, "clips": measurements}


def author(archive_path, output, selected):
    original = archive_path.read_bytes()
    if sha(original) != ARCHIVE_SHA:
        raise ValueError("The archive differs from the verified selected Characters PSX 1.2 source")
    relative = CAST[selected.id]
    entries = {
        "rig": PREFIX + "Models/Rig/" + relative,
        "static": PREFIX + "Models/No-Rig/" + relative,
        "atlas": PREFIX + "Textures/" + Path(relative).stem + ".png",
    }
    with tempfile.TemporaryDirectory(prefix="selected-character-local-", dir=output) as temp, ZipFile(archive_path) as archive:
        sources = {}
        hashes = {}
        for key, entry in entries.items():
            binary = archive.read(entry)
            path = Path(temp) / (key + "_" + Path(entry).name)
            path.write_bytes(binary)
            sources[key] = path
            hashes[key] = sha(binary)
        arm, mesh, provenance = align_existing_rig(sources["rig"], sources["static"], selected)
        retain_atlas(mesh, sources["atlas"], selected)
        scene = bpy.context.scene
        scene.unit_settings.system = "METRIC"
        scene.render.fps = FPS
        scene.frame_start = 1
        scene.frame_end = max(CLIPS.values()) + 1
        animation = animate(arm, selected)
        provenance["four_weight_comparison"] = compare_four_weights(arm, mesh)
        for track in animation.nla_tracks:
            track.mute = track.name != "idle"
        scene.frame_set(1)
        bpy.context.preferences.filepaths.save_version = 0
        bpy.ops.wm.save_as_mainfile(filepath=str(output / (selected.id + ".blend")), compress=True)
        # Export bind pose plus separate named actions, without the constant FBX take.
        for track in animation.nla_tracks:
            track.mute = False
        bpy.ops.object.select_all(action="DESELECT")
        arm.select_set(True)
        mesh.select_set(True)
        glb = output / (selected.id + ".glb")
        bpy.ops.export_scene.gltf(filepath=str(glb), export_format="GLB", use_selection=True,
            export_animations=True, export_animation_mode="NLA_TRACKS", export_force_sampling=True,
            export_all_influences=False, export_yup=True)
        provenance.update({"archive_sha256": ARCHIVE_SHA, "members": entries, "member_sha256": hashes,
            "glb_sha256": sha(glb.read_bytes()), "model_id": selected.id, "skin_joints_source": 33,
            "world_axes": "+Y up, -Z forward", "walk_cycle_metres": STRIDE_METRES,
            "scope": "Private local derivative of the selected source. Original mesh and atlas, new motion."})
        (output / "provenance.json").write_text(json.dumps(provenance, indent=2) + "\n", encoding="utf-8")
        print("SELECTED CHARACTER MOTION EXPORTED", glb, provenance, flush=True)


def read_glb(path):
    content = path.read_bytes()
    if content[:4] != b"glTF":
        raise ValueError("Expected an exported GLB")
    size, chunk = struct.unpack_from("<I4s", content, 12)
    if chunk != b"JSON":
        raise ValueError("Missing GLB JSON")
    binary_size, binary_chunk = struct.unpack_from("<I4s", content, 20 + size)
    if binary_chunk != b"BIN\x00":
        raise ValueError("Missing GLB binary chunk")
    return json.loads(content[20:20 + size]), memoryview(content)[28 + size:28 + size + binary_size]


def raw_report(path, provenance, selected):
    model, binary = read_glb(path)
    skins = model["skins"]
    objects = [n for n in model["nodes"] if "mesh" in n]
    if len(skins) != 1 or len(objects) != 1 or objects[0].get("skin") != 0:
        raise ValueError("Expected one weighted visible source mesh")
    if any("matrix" in node for node in model["nodes"]):
        raise ValueError("Expected explicit TRS hierarchy")
    access = model["accessors"]
    skin = skins[0]
    inverse = access[skin["inverseBindMatrices"]]
    if inverse["type"] != "MAT4" or inverse["count"] != len(skin["joints"]):
        raise ValueError("Invalid inverse bind matrices")
    animations = {}
    for clip in model["animations"]:
        samplers = clip["samplers"]
        if any(s.get("interpolation", "LINEAR") not in ("LINEAR", "STEP") for s in samplers):
            raise ValueError("Runtime requires LINEAR or STEP channels")
        times = [access[s["input"]] for s in samplers]
        animations[clip["name"]] = {"channels": len(clip["channels"]), "duration_s":
            round(max(a["max"][0] for a in times) - min(a["min"][0] for a in times), 6)}
    if set(animations) != set(CLIPS):
        raise ValueError("The exact two motion clip names are required")
    triangles = 0
    for primitive in model["meshes"][objects[0]["mesh"]]["primitives"]:
        attributes = primitive["attributes"]
        if not {"JOINTS_0", "WEIGHTS_0", "TEXCOORD_0"}.issubset(attributes) or "JOINTS_1" in attributes:
            raise ValueError("Expected the original UV map and one set of up to four weights")
        if access[attributes["JOINTS_0"]]["type"] != "VEC4" or access[attributes["WEIGHTS_0"]]["type"] != "VEC4":
            raise ValueError("Expected four-component skin accessors")
        triangles += access[primitive["indices"]]["count"] // 3
    if triangles != selected.triangles or len(model["images"]) != 1:
        raise ValueError("Changed the selected source topology or atlas")
    image = model["images"][0]
    view = model["bufferViews"][image["bufferView"]]
    offset = view.get("byteOffset", 0)
    atlas = binary[offset:offset + view["byteLength"]]
    if image.get("mimeType") != "image/png" or bytes(atlas[12:16]) != b"IHDR":
        raise ValueError("Expected the packed source PNG")
    atlas_size = struct.unpack_from(">II", atlas, 16)
    if atlas_size != (512, 512) or sha(atlas) != provenance["member_sha256"]["atlas"]:
        raise ValueError("The embedded atlas differs byte-for-byte from the selected original")
    return {"triangles": triangles, "joints": len(skin["joints"]), "nodes": len(model["nodes"]),
        "atlas_size": atlas_size, "atlas_sha256": sha(atlas), "clips": animations}


def sample(arm, clip, phase):
    animation = arm.animation_data
    animation.action = None
    enabled = []
    for track in animation.nla_tracks:
        track.mute = track.name != clip
        if not track.mute:
            enabled.extend(track.strips)
    if not enabled:
        raise ValueError("Missing reimported track " + clip)
    begin = min(strip.frame_start for strip in enabled)
    end = max(strip.frame_end for strip in enabled)
    frame = begin + (end - begin) * phase
    bpy.context.scene.frame_set(math.floor(frame), subframe=frame % 1)
    checkpoint()


def bounds(points):
    return [[round(f(v[axis] for v in points), 6) for axis in range(3)] for f in (min, max)]


def create_studio():
    scene = bpy.context.scene
    scene.render.engine = "CYCLES"
    scene.cycles.samples = 10
    scene.cycles.use_denoising = True
    scene.render.resolution_x = scene.render.resolution_y = 720
    scene.render.resolution_percentage = 100
    scene.render.image_settings.file_format = "PNG"
    scene.world = bpy.data.worlds.new("Private review studio")
    scene.world.color = (.26, .26, .28)
    scene.view_settings.view_transform = "AgX"
    bpy.ops.mesh.primitive_plane_add(size=200, location=(0, 0, -.004))
    floor = bpy.context.object
    ground = bpy.data.materials.new("Neutral review ground")
    ground.use_nodes = True
    ground.node_tree.nodes["Principled BSDF"].inputs["Base Color"].default_value = (.095, .106, .115, 1)
    floor.data.materials.append(ground)
    for position, energy, size, rgb in (
        ((-2.7, 3.1, 4.3), 390, 2.8, (1, .94, .86)),
        ((2.7, 1.5, 2.9), 240, 2.6, (.78, .88, 1)),
        ((.8, -3.2, 3.1), 340, 2.0, (1, .89, .82)),
    ):
        bpy.ops.object.light_add(type="AREA", location=position)
        light = bpy.context.object
        light.data.energy, light.data.size, light.data.color = energy, size, rgb
        light.rotation_euler = (Vector((0, 0, .92)) - light.location).to_track_quat("-Z", "Y").to_euler()
    bpy.ops.object.camera_add()
    camera = bpy.context.object
    camera.data.type = "ORTHO"
    scene.camera = camera
    return camera


def inspect(output, selected):
    bpy.ops.wm.read_factory_settings(use_empty=True)
    scene = bpy.context.scene
    scene.render.fps = FPS
    glb = output / (selected.id + ".glb")
    provenance = json.loads((output / "provenance.json").read_text(encoding="utf-8"))
    if sha(glb.read_bytes()) != provenance["glb_sha256"]:
        raise ValueError("Candidate changed after source binding")
    report = raw_report(glb, provenance, selected)
    if "four_weight_comparison" in provenance:
        report["four_weight_comparison"] = provenance["four_weight_comparison"]
    bpy.ops.import_scene.gltf(filepath=str(glb))
    arm, = [o for o in scene.objects if o.type == "ARMATURE"]
    mesh, = [o for o in scene.objects if o.type == "MESH"
             and any(m.type == "ARMATURE" and m.object == arm for m in o.modifiers)]
    # Blender's glTF importer also creates viewport widgets for the imported bones.
    for obj in scene.objects:
        if obj.type == "MESH" and obj != mesh:
            obj.hide_render = True
    original_verts = worlds(mesh)
    report["reimport_mesh_vertices"] = len(original_verts)
    height = max(p.z for p in original_verts) - min(p.z for p in original_verts)
    report["samples"] = {}
    for clip in CLIPS:
        states = []
        for phase in (i / 24 for i in range(25)):
            sample(arm, clip, phase)
            poses = worlds(mesh, evaluated=True)
            if any(not math.isfinite(n) for point in poses for n in point):
                raise ValueError("Non-finite deformed geometry")
            states.append(poses)
        anchor = states[0]
        lowest = [min(v.z for v in pose) for pose in states]
        excursion = max((a - b).length for pose in states for a, b in zip(anchor, pose))
        loop = max((a - b).length for a, b in zip(anchor, states[-1]))
        report["samples"][clip] = {"ground_min_range_m": [round(min(lowest), 6), round(max(lowest), 6)],
            "max_vertex_motion_m": round(excursion, 6), "loop_error_m": round(loop, 7),
            "bounds_z_up": [bounds(pose) for pose in states]}
        if max(abs(n) for n in lowest) > .031 or loop > .005 or excursion < .002:
            raise ValueError(f"Pose coverage failed for {clip}: {report['samples'][clip]}")
    report.update({"glb_sha256": provenance["glb_sha256"], "private_only": True})
    (output / "inspection.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    camera = create_studio()
    clay = bpy.data.materials.new("Neutral clay")
    clay.use_nodes = True
    clay.node_tree.nodes["Principled BSDF"].inputs["Base Color"].default_value = (.38, .37, .36, 1)
    center, framing = height / 2, height + .245
    views = [
        ("idle-front", "idle", 0, (0, 4, 1.38), (0, 0, center), framing),
        ("idle-rear", "idle", .25, (-1, -4, 1.48), (0, 0, center), framing),
        ("idle-detail", "idle", .25, (-1.9, 3.2, 1.98), (0, 0, height * .774), height * .57),
        ("walk-contact", "walk", 0, (3.8, 2.2, 1.44), (0, 0, center - .02), framing),
        ("walk-swing", "walk", .25, (3.8, 2.2, 1.44), (0, 0, center - .02), framing),
        ("walk-clay", "walk", .67, (-2.8, 2.9, 1.60), (0, 0, center - .02), framing),
    ]
    for name, clip, phase, position, target, scale in views:
        sample(arm, clip, phase)
        camera.location = position
        camera.rotation_euler = (Vector(target) - camera.location).to_track_quat("-Z", "Y").to_euler()
        camera.data.ortho_scale = scale
        if name == "walk-clay":
            for slot in mesh.material_slots:
                slot.material = clay
        scene.render.filepath = str(output / (name + ".png"))
        bpy.ops.render.render(write_still=True)
    report["preview_sha256"] = {name: sha((output / (name + ".png")).read_bytes()) for name, *_ in views}
    (output / "inspection.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print("SELECTED CHARACTER INSPECTED", {k: v for k, v in report.items() if k != "samples"}, flush=True)
    for clip, result in report["samples"].items():
        print(clip, {k: v for k, v in result.items() if k != "bounds_z_up"}, flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--archive", type=Path, default=SOURCE)
    parser.add_argument("--character", choices=CHARACTERS, default="warden")
    parser.add_argument("--output", type=Path)
    parser.add_argument("--inspect", action="store_true")
    opts = parser.parse_args(sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else [])
    selected = CHARACTERS[opts.character]
    out = (opts.output or ROOT / "build/candidates" / ("psx-" + opts.character + "-motion")).resolve()
    out.mkdir(parents=True, exist_ok=True)
    if opts.inspect:
        inspect(out, selected)
    else:
        author(opts.archive.resolve(), out, selected)


if __name__ == "__main__":
    main()
