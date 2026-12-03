"""Make and inspect a private weighted rig study for the selected Monsters_02 Harrower.

Run from Blender 5 in background with this script. Add -- --inspect to reimport
the finished GLB and render the privately staged evidence. Add --knee-study
after -- to work in the separate third-attempt folder. No third-party art is
embedded in this script.
"""
import argparse
import json
import math
from pathlib import Path
import struct
import sys
import tempfile
from zipfile import ZipFile

import bpy
from mathutils import Matrix, Quaternion, Vector
from mathutils.bvhtree import BVHTree

sys.path.insert(0, str(Path(__file__).resolve().parent))
from prepare_psx_character_motion import (
    ARCHIVE_SHA, BONE_PREFIX, PREFIX, SOURCE, Character, MotionRig, bounds, checkpoint,
    create_studio, ground_origin, import_fbx, original_uvs, read_glb, retain_atlas, sample, sha, worlds,
)

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "build/candidates/psx-harrower-rig"
CHARACTER = Character("psx-begotten-harrower", "Monsters02_StudyRig", "Monsters 02 original atlas", 413, 822)
SOURCE_BODY = PREFIX + "Models/No-Rig/Killer_M/Character_Monster_02.fbx"
SOURCE_ATLAS = PREFIX + "Textures/Character_Monster_02.png"
FPS = 30
CLIPS = {"idle": 72, "walk": 33}
STRIDE = .68

# The selected body already has a forward head and a continuous right forearm blade.
# All pivots are measured in the normalized Blender (+Y forward, +Z up) body.
AXIAL_RIG = (
    ("Hips", None, (0, -.060, .766), (0, -.057, .862)),
    ("Spine", "Hips", (0, -.059, .852), (0, -.078, .966)),
    ("Spine1", "Spine", (0, -.078, .966), (0, -.091, 1.109)),
    ("Spine2", "Spine1", (0, -.091, 1.109), (0, -.068, 1.323)),
    ("Neck", "Spine2", (0, -.062, 1.324), (0, -.030, 1.426)),
    ("Head", "Neck", (0, -.030, 1.426), (0, .011, 1.635)),
)
MOTION_JOINTS = (
    "Hips", "Spine1", "Spine2", "Neck", "Head", "LeftArm", "LeftForeArm",
    "RightArm", "RightBlade", "LeftUpLeg", "LeftLeg", "LeftFoot",
    "RightUpLeg", "RightLeg", "RightFoot",
)


def joint_layout():
    yield from AXIAL_RIG
    for sign, side in ((-1, "Left"), (1, "Right")):
        shoulder = (sign * .182, -.074, 1.244)
        elbow = (sign * .247, -.093, 1.024)
        yield side + "Shoulder", "Spine2", (sign * .038, -.062, 1.307), shoulder
        yield side + "Arm", side + "Shoulder", shoulder, elbow
        if side == "Right":
            yield "RightBlade", "RightArm", elbow, (.283, .027, .509)
        else:
            wrist = (-.275, -.080, .785)
            yield "LeftForeArm", "LeftArm", elbow, wrist
            yield "LeftHand", "LeftForeArm", wrist, (-.285, -.060, .642)
        hip = (sign * .111, -.056, .784)
        knee = (sign * .119, -.055, .435)
        ankle = (sign * .116, -.058, .061)
        toe = (sign * .117, .079, .020)
        yield side + "UpLeg", "Hips", hip, knee
        yield side + "Leg", side + "UpLeg", knee, ankle
        yield side + "Foot", side + "Leg", ankle, toe
        yield side + "Toe", side + "Foot", toe, (sign * .117, .114, .016)


def make_rig(mesh):
    data = bpy.data.armatures.new("Monsters 02 measured skeleton")
    arm = bpy.data.objects.new(CHARACTER.rig_name, data)
    bpy.context.collection.objects.link(arm)
    bpy.ops.object.select_all(action="DESELECT")
    bpy.context.view_layer.objects.active = arm
    arm.select_set(True)
    bpy.ops.object.mode_set(mode="EDIT")
    for name, parent, start, end in joint_layout():
        bone = data.edit_bones.new(BONE_PREFIX + name)
        bone.head, bone.tail = start, end
        if parent:
            bone.parent = data.edit_bones[BONE_PREFIX + parent]
            bone.use_connect = (bone.head - bone.parent.tail).length < .0001
    bpy.ops.object.mode_set(mode="OBJECT")
    mesh.select_set(True)
    bpy.ops.object.parent_set(type="ARMATURE_AUTO")
    if mesh.parent != arm or not any(m.type == "ARMATURE" and m.object == arm for m in mesh.modifiers):
        raise ValueError("Could not bind the original Harrower to its new skeleton")
    for joint in arm.pose.bones:
        joint.rotation_mode = "QUATERNION"
    arm.show_in_front = True
    checkpoint()
    return arm


def smoothstep(value):
    value = max(0., min(1., value))
    return value * value * (3. - 2. * value)


def blade_vertices(mesh):
    """Keep the original blade in a single deform branch down from its own elbow."""
    points = mesh.data.vertices
    available = {v.index for v in points if v.co.x > .183 and v.co.z < 1.044}
    seed = min(available, key=lambda index: points[index].co.z)
    neighbors = {i: [] for i in available}
    for edge in mesh.data.edges:
        a, b = edge.vertices
        if a in neighbors and b in neighbors:
            neighbors[a].append(b)
            neighbors[b].append(a)
    attached, queue = {seed}, [seed]
    while queue:
        for index in neighbors[queue.pop()]:
            if index not in attached:
                attached.add(index)
                queue.append(index)
    if points[seed].co.z > .52 or len(attached) < 20:
        raise ValueError("The selected creature no longer has the measured right blade")
    return attached


def assign_weights(mesh, vertex, weights):
    chosen = sorted(((name, weight) for name, weight in weights.items() if weight > .00001),
        key=lambda pair: pair[1], reverse=True)[:4]
    total = sum(weight for _, weight in chosen)
    if total < .000001:
        raise ValueError(f"Bone-heat weighting left vertex {vertex.index} unweighted")
    groups = mesh.vertex_groups
    for group_index in [g.group for g in vertex.groups]:
        groups[group_index].remove([vertex.index])
    for name, weight in chosen:
        groups[name].add([vertex.index], weight / total, "REPLACE")


def soften_knee_weights(mesh):
    """Distribute bending over a wider portion of the sparse original knee rings."""
    groups = mesh.vertex_groups
    patched = 0
    for vertex in mesh.data.vertices:
        point = vertex.co
        if abs(point.x) >= .185 or not .30 < point.z < .61:
            continue
        side = "Left" if point.x < 0 else "Right"
        blend = smoothstep((point.z - .30) / .067) * smoothstep((.61 - point.z) / .075)
        thigh = smoothstep((point.z - (.448 - .310 / 2)) / .310)
        weights = {groups[g.group].name: g.weight * (1 - blend) for g in vertex.groups}
        for joint, coefficient in (("UpLeg", thigh), ("Leg", 1 - thigh)):
            key = BONE_PREFIX + side + joint
            weights[key] = weights.get(key, 0.) + coefficient * blend
        assign_weights(mesh, vertex, weights)
        patched += 1
    return patched


def configure_weights(mesh, knee_study):
    groups = mesh.vertex_groups
    blade = blade_vertices(mesh)
    for vertex in mesh.data.vertices:
        point = vertex.co
        side = "Left" if point.x < 0 else "Right"
        weights = {groups[g.group].name: g.weight for g in vertex.groups if g.weight > .00001}
        # The contact soles and biological blade are special-purpose parts of the
        # original continuous mesh. Do not let automatic heat cross-talk between limbs.
        if point.z < .092:
            ankle = smoothstep((point.z - .039) / .058)
            weights = {BONE_PREFIX + side + "Foot": 1 - ankle, BONE_PREFIX + side + "Leg": ankle}
        if vertex.index in blade:
            upper = smoothstep((point.z - .939) / .143)
            weights = {BONE_PREFIX + "RightBlade": 1 - upper, BONE_PREFIX + "RightArm": upper}
        if abs(point.x) < .185 and .30 < point.z < .61:
            # Heat weights were abrupt near the sparse front kneecap ring. Spread
            # the transition through the source's existing long knee quads.
            blend = smoothstep((point.z - .30) / .065) * smoothstep((.61 - point.z) / .075)
            thigh = smoothstep((point.z - .342) / .196)
            weights = {name: weight * (1 - blend) for name, weight in weights.items()}
            for joint, coefficient in (("UpLeg", thigh), ("Leg", 1 - thigh)):
                key = BONE_PREFIX + side + joint
                weights[key] = weights.get(key, 0.) + coefficient * blend
        assign_weights(mesh, vertex, weights)
    patched = soften_knee_weights(mesh) if knee_study else 0
    checkpoint()
    return {"source_vertices": len(mesh.data.vertices), "weighted_vertices": sum(bool(v.groups) for v in mesh.data.vertices),
        "max_influences": max(len(v.groups) for v in mesh.data.vertices),
        "broader_knee_blend_vertices": patched,
        "blade_branch_vertices": len(blade),
        "sole_vertices": sum(v.co.z < .039 for v in mesh.data.vertices),
        "max_weight_sum_error": max(abs(1 - sum(g.weight for g in v.groups)) for v in mesh.data.vertices)}


class HarrowerMotion(MotionRig):
    def pose(self, clip, phase):
        for joint in self.joints.values():
            joint.matrix_basis = Matrix.Identity(4)
        checkpoint()
        cycle = math.tau * phase
        walking = clip == "walk"
        hip = self.ref["Hips"].translation.copy()
        hip.z += (-.025 - .007 * math.cos(2 * cycle)) if walking else -.0035 * math.sin(math.pi * phase) ** 2
        if walking:
            hip.x -= .015 * math.sin(cycle)
        hip_yaw = .027 * math.cos(cycle) if walking else .012 * math.sin(cycle)
        self.set_world("Hips", Quaternion((0, 0, 1), hip_yaw) @ self.ref["Hips"].to_quaternion(), hip)
        # Tuck the shoulders and leave the eyes above the gait. The blade leads only
        # slightly and its long edge stays stiff, unlike the opposite articulated hand.
        self.turn("Spine1", (1, 0, 0), -.054 if walking else -.017 * math.sin(cycle))
        self.turn("Spine2", (0, 0, 1), -.080 * math.cos(cycle) if walking else .016 * math.sin(cycle))
        self.turn("Neck", (1, 0, 0), .041 if walking else .013 * math.sin(cycle))
        self.turn("Head", (0, 0, 1), .055 * math.sin(cycle) if walking else .065 * math.sin(cycle))
        self.turn("LeftArm", (1, 0, 0), -.27 * math.cos(cycle) if walking else .025 * math.sin(cycle))
        self.turn("LeftForeArm", (1, 0, 0), .11 if walking else .026 * math.sin(cycle))
        self.turn("RightArm", (1, 0, 0), .095 + .15 * math.cos(cycle) if walking else -.024 * math.sin(cycle))
        self.turn("RightBlade", (1, 0, 0), .04 if walking else .014 * math.sin(cycle))
        for side in ("Left", "Right"):
            ankle = self.ref[side + "Foot"].translation.copy()
            toe_pitch = 0.
            if walking:
                u = (phase + (0.5 if side == "Right" else 0.)) % 1.
                if u <= .5:
                    ankle.y += STRIDE * (.25 - u)
                else:
                    t = 2 * (u - .5)
                    rise = math.sin(math.pi * t)
                    ankle.y += STRIDE * (-.25 + .5 * smoothstep(t))
                    ankle.z += .060 * rise ** 1.65
                    toe_pitch = .095 * rise
            self.place_foot(side, ankle, toe_pitch, walking)


def animate(arm):
    rig = HarrowerMotion(arm)
    timeline = arm.animation_data_create()
    for clip, duration in CLIPS.items():
        action = bpy.data.actions.new(clip)
        timeline.action = action
        previous = {}
        for frame in range(duration + 1):
            rig.pose(clip, frame / duration)
            for name in MOTION_JOINTS:
                joint = rig.joints[name]
                if name in previous and joint.rotation_quaternion.dot(previous[name]) < 0:
                    joint.rotation_quaternion.negate()
                previous[name] = joint.rotation_quaternion.copy()
                joint.keyframe_insert("location", frame=frame + 1, group=joint.name)
                joint.keyframe_insert("rotation_quaternion", frame=frame + 1, group=joint.name)
        timeline.action = None
        track = timeline.nla_tracks.new()
        track.name = clip
        track.strips.new(clip, 1, action)
        track.mute = True
    for joint in rig.joints.values():
        joint.matrix_basis = Matrix.Identity(4)
    checkpoint()
    return timeline


def original_blade_clearance(arm, mesh):
    """Compare the original blade and leg surfaces at 61 phases per authored loop."""
    bind = worlds(mesh)
    branch = blade_vertices(mesh)
    mesh.data.calc_loop_triangles()
    blade = [tuple(t.vertices) for t in mesh.data.loop_triangles
             if all(i in branch and bind[i].z < .939 for i in t.vertices)]
    legs = [tuple(t.vertices) for t in mesh.data.loop_triangles
            if all(abs(bind[i].x) < .185 and bind[i].z < .78 for i in t.vertices)]
    report = {}
    for clip in CLIPS:
        collisions = 0
        clearance = float("inf")
        for phase in (i / 60 for i in range(61)):
            sample(arm, clip, phase)
            pose = worlds(mesh, evaluated=True)
            edge = BVHTree.FromPolygons(pose, blade, all_triangles=True)
            body = BVHTree.FromPolygons(pose, legs, all_triangles=True)
            collisions += len(edge.overlap(body))
            clearance = min(clearance, min(body.find_nearest(pose[i])[3] for i in branch))
        report[clip] = {"samples": 61, "blade_leg_intersections": collisions,
            "min_blade_region_vertex_to_leg_m": clearance}
        if collisions:
            raise ValueError("The attached right blade crosses a leg during " + clip)
    return report


def author(archive_path, out, knee_study):
    if sha(archive_path.read_bytes()) != ARCHIVE_SHA:
        raise ValueError("The selected Monsters 02 archive has changed")
    with tempfile.TemporaryDirectory(prefix="private-harrower-input-", dir=out) as temp, ZipFile(archive_path) as archive:
        body_bytes, atlas_bytes = archive.read(SOURCE_BODY), archive.read(SOURCE_ATLAS)
        body = Path(temp) / Path(SOURCE_BODY).name
        atlas = Path(temp) / Path(SOURCE_ATLAS).name
        body.write_bytes(body_bytes)
        atlas.write_bytes(atlas_bytes)
        mesh = import_fbx(body)
        if len(mesh.data.vertices) != CHARACTER.vertices or len(mesh.data.loop_triangles) != CHARACTER.triangles:
            raise ValueError("The original selected body has changed")
        original_uvs_by_loop = original_uvs(mesh)
        source = worlds(mesh)
        placement = Matrix.Rotation(math.pi / 2, 4, "Z") @ Matrix.Translation(-ground_origin(source))
        mesh.data.transform(placement @ mesh.matrix_world)
        mesh.parent = None
        mesh.matrix_world = Matrix.Identity(4)
        mesh.name = CHARACTER.id
        expected_bind = [placement @ p for p in source]
        retain_atlas(mesh, atlas, CHARACTER)
        arm = make_rig(mesh)
        weights = configure_weights(mesh, knee_study)
        if weights["weighted_vertices"] != CHARACTER.vertices or weights["max_weight_sum_error"] > 1e-6:
            raise ValueError("Incomplete or unnormalized weights")
        bind_error = max((a - b).length for a, b in zip(expected_bind, worlds(mesh, evaluated=True)))
        uv_delta = max(abs(a - b) for u, v in zip(original_uvs_by_loop, original_uvs(mesh)) for a,b in zip(u,v))
        if bind_error > 1e-6 or uv_delta:
            raise ValueError("New rig altered the original normalized rest geometry or UVs")
        scene = bpy.context.scene
        scene.unit_settings.system = "METRIC"
        scene.render.fps = FPS
        scene.frame_start = 1
        scene.frame_end = max(CLIPS.values()) + 1
        animation = animate(arm)
        clearance = original_blade_clearance(arm, mesh)
        for track in animation.nla_tracks:
            track.mute = track.name != "idle"
        scene.frame_set(1)
        bpy.context.preferences.filepaths.save_version = 0
        bpy.ops.wm.save_as_mainfile(filepath=str(out / (CHARACTER.id + ".blend")), compress=True)
        for track in animation.nla_tracks:
            track.mute = False
        bpy.ops.object.select_all(action="DESELECT")
        arm.select_set(True)
        mesh.select_set(True)
        glb = out / (CHARACTER.id + ".glb")
        bpy.ops.export_scene.gltf(filepath=str(glb), export_format="GLB", use_selection=True,
            export_animations=True, export_animation_mode="NLA_TRACKS", export_force_sampling=True,
            export_all_influences=False, export_yup=True)
        report = {"archive_sha256": ARCHIVE_SHA, "source_body_sha256": sha(body_bytes),
            "source_atlas_sha256": sha(atlas_bytes), "source_body": SOURCE_BODY,
            "source_atlas": SOURCE_ATLAS, "glb_sha256": sha(glb.read_bytes()),
            "source_bind_vertex_error_m": bind_error, "source_uv_delta": uv_delta,
            "world_axes": "+Y up, -Z forward", "stride_metres": STRIDE,
            "authored_weights": weights, "blade_clearance": clearance, "model_id": CHARACTER.id, "private_only": True}
        (out / "provenance.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print("HARROWER_STUDY_EXPORTED", report, flush=True)


def verify_glb(path, source):
    data, binary = read_glb(path)
    skin, = data["skins"]
    model, = [node for node in data["nodes"] if "mesh" in node]
    if model.get("skin") != 0 or len(skin["joints"]) != len(list(joint_layout())):
        raise ValueError("Expected the exact weighted skeleton")
    image, = data["images"]
    view = data["bufferViews"][image["bufferView"]]
    offset = view.get("byteOffset", 0)
    content = binary[offset:offset + view["byteLength"]]
    if image.get("mimeType") != "image/png" or bytes(content[12:16]) != b"IHDR":
        raise ValueError("Expected the original embedded atlas")
    size = struct.unpack_from(">II", content, 16)
    if size != (512, 512) or sha(content) != source["source_atlas_sha256"]:
        raise ValueError("The exported texture differs from the selected original")
    access = data["accessors"]
    triangles = 0
    for p in data["meshes"][model["mesh"]]["primitives"]:
        attrs = p["attributes"]
        if not {"TEXCOORD_0","JOINTS_0","WEIGHTS_0"}.issubset(attrs) or "JOINTS_1" in attrs:
            raise ValueError("Expected the existing UVs and four weighted influences")
        triangles += access[p["indices"]]["count"] // 3
    if triangles != CHARACTER.triangles:
        raise ValueError("The skinned export changed source topology")
    clips = {}
    for clip in data["animations"]:
        times = [access[s["input"]] for s in clip["samplers"]]
        clips[clip["name"]] = {"seconds": round(max(x["max"][0] for x in times) -
                 min(x["min"][0] for x in times), 6), "channels": len(clip["channels"])}
    if set(clips) != set(CLIPS):
        raise ValueError("The runtime export did not keep both authored loops")
    return {"triangle_count": triangles, "joints": len(skin["joints"]), "atlas_size": size,
            "atlas_sha256": sha(content), "clips": clips, "visible_meshes": 1}


def inspect(out):
    bpy.ops.wm.read_factory_settings(use_empty=True)
    scene = bpy.context.scene
    scene.render.fps = FPS
    path = out / (CHARACTER.id + ".glb")
    provenance = json.loads((out / "provenance.json").read_text(encoding="utf-8"))
    if sha(path.read_bytes()) != provenance["glb_sha256"]:
        raise ValueError("The candidate does not match its source record")
    report = verify_glb(path, provenance)
    bpy.ops.import_scene.gltf(filepath=str(path))
    arm, = [o for o in scene.objects if o.type == "ARMATURE"]
    mesh, = [o for o in scene.objects if o.type == "MESH"
             and any(m.type == "ARMATURE" and m.object == arm for m in o.modifiers)]
    for obj in scene.objects:
        if obj.type == "MESH" and obj != mesh:
            obj.hide_render = True
    bind = worlds(mesh)
    relevant_edges = [(a, b, (bind[a] - bind[b]).length) for a,b in (edge.vertices for edge in mesh.data.edges)
                      if (bind[a] - bind[b]).length > .015]
    report["bind_bounds_blender_z_up"] = bounds(bind)
    report["pose_samples"] = {}
    for clip in CLIPS:
        poses = []
        for i in range(25):
            sample(arm, clip, i / 24)
            vertices = worlds(mesh, evaluated=True)
            if any(not math.isfinite(n) for p in vertices for n in p):
                raise ValueError("Non-finite animated character")
            poses.append(vertices)
        envelope = [bounds(pose) for pose in poses]
        lowest = [pose[0][2] for pose in envelope]
        top = [pose[1][2] for pose in envelope]
        movement = max((a - b).length for pose in poses for a,b in zip(poses[0], pose))
        loop_error = max((a - b).length for a,b in zip(poses[0], poses[-1]))
        edge_scale = max((pose[a] - pose[b]).length / length for pose in poses for a,b,length in relevant_edges)
        report["pose_samples"][clip] = {"lowest_m": [min(lowest), max(lowest)], "top_m": [min(top), max(top)],
            "largest_vertex_motion_m": movement, "loop_error_m": loop_error,
            "worst_edge_scale_over_15mm": edge_scale, "bounds_blender_z_up": envelope}
        # Keep the same native body envelope and ground tolerance, rather than stretching the source.
        if max(abs(v) for v in lowest) > .023 or min(top) < 1.60 or loop_error > .005 or movement < .002:
            raise ValueError(f"{clip} body envelope or loop failed: {report['pose_samples'][clip]}")
    report["glb_sha256"] = provenance["glb_sha256"]
    (out / "inspection.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    camera = create_studio()
    clay = bpy.data.materials.new("Neutral joint clay")
    clay.use_nodes = True
    clay.node_tree.nodes["Principled BSDF"].inputs["Base Color"].default_value = (.35,.34,.33,1)
    scene.render.resolution_x = scene.render.resolution_y = 700
    views = [
        ("idle-front", "idle", 0, (0, 4, 1.29), (0, 0, .84), 1.92),
        ("idle-rear", "idle", .13, (-1, -4, 1.3), (0, 0, .84), 1.92),
        ("idle-detail", "idle", .25, (2.2, 3.9, 1.52), (0, 0, 1.13), 1.23),
        ("stalk-contact", "walk", 0, (4.2, 1.8, 1.22), (0, 0, .81), 1.90),
        ("stalk-swing", "walk", .29, (4.2, 1.8, 1.22), (0, 0, .81), 1.90),
        ("stalk-clay", "walk", .63, (-2.9, 3.7, 1.31), (0, 0, .81), 1.90),
    ]
    for name, clip, phase, loc, target, size in views:
        sample(arm, clip, phase)
        camera.location = loc
        camera.rotation_euler = (Vector(target) - camera.location).to_track_quat("-Z", "Y").to_euler()
        camera.data.ortho_scale = size
        if name.endswith("clay"):
            for slot in mesh.material_slots:
                slot.material = clay
        scene.render.filepath = str(out / (name + ".png"))
        bpy.ops.render.render(write_still=True)
    report["preview_sha256"] = {name: sha((out / (name + ".png")).read_bytes()) for name,*_ in views}
    (out / "inspection.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print("HARROWER_STUDY_INSPECTED", {k:v for k,v in report.items() if k!="pose_samples"}, flush=True)
    for clip, metrics in report["pose_samples"].items():
        print(clip, {k:v for k,v in metrics.items() if k!="bounds_blender_z_up"}, flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--archive", type=Path, default=SOURCE)
    parser.add_argument("--inspect", action="store_true")
    parser.add_argument("--knee-study", action="store_true",
                        help="Write or inspect the separate third knee-weight iteration")
    opts = parser.parse_args(sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else [])
    out = OUT / "attempt-3" if opts.knee_study else OUT
    out.mkdir(parents=True, exist_ok=True)
    if opts.inspect:
        inspect(out)
    else:
        author(opts.archive.resolve(), out, opts.knee_study)


if __name__ == "__main__":
    main()
