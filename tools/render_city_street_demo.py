"""Build and inspect the 9 x 9 m city diner and fuel-stop example on plot-10."""
from dataclasses import dataclass
import hashlib
import json
import math
from pathlib import Path
import struct
import sys
from zipfile import ZipFile

import bmesh
import bpy
from mathutils import Matrix, Vector

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
from build_city_associated_demo import bounds, fresh_scene, is_glazing, mesh_objects, tree
from inspect_structure_quality import inspect
from structure_art import render_export

ID = "city-street-demo"
OUT = ROOT / "build/candidates" / ID
PREVIEWS = ROOT / "previews/city-sections/street-demo"
EXPORT = OUT / f"{ID}.glb"
CIVIC = "city-associated-civic-brick"
PLOT_ID = "plot-10"
FLOOR = .12


@dataclass(frozen=True)
class Pose:
    id: str
    model: str
    location: tuple
    yaw: float = 0
    scale: float = 1
    role: str = "structure"

    def matrix(self):
        return (Matrix.Translation(self.location)
                @ Matrix.Rotation(math.radians(self.yaw), 4, "Z")
                @ Matrix.Scale(self.scale, 4))


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def write_json(path, value):
    path.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8")


def layout():
    for x in range(-4, 5):
        for y in range(-4, 5):
            # Interior cells are covered by raised civic floor slabs. Keep
            # paving continuous outside the footprint and along the routes.
            if x <= 1 and y <= -2:
                continue
            if (x, y) in {(-4, 1), (-4, 2), (4, -4), (4, -3), (4, -2)}:
                model = "grass"
            elif x <= 0 or y < -1:
                model = "road-asphalt-pavement"
            else:
                model = "road-asphalt-center"
            yield Pose(f"site-floor_{x}_{y}", model, (x, y, 0), role="pavement")

    for x, label in ((-3, "entry"), (0, "service")):
        for role in ("floor", "roof"):
            yield Pose(f"diner-{label}-{role}", f"{CIVIC}-{role}", (x, -3, 0), role=role)
        yield Pose(f"diner-{label}-back", f"{CIVIC}-wall", (x, -4.5, 0), 180)
    yield Pose("diner-door", f"{CIVIC}-wall-door", (-3, -1.5, 0))
    yield Pose("diner-window", f"{CIVIC}-wall-window", (0, -1.5, 0))
    yield Pose("diner-west-wall", f"{CIVIC}-wall-return", (-4.5, -3, 0), 90)
    yield Pose("diner-east-wall", f"{CIVIC}-wall-return", (1.5, -3, 0), -90)
    yield Pose("diner-sign", "city-street-diner-sign", (0, -1.496, 2.34))
    yield Pose("diner-entrance-awning", "city-street-striped-awning", (-3, -1.492, 2.23))

    yield Pose("diner-sideboard", "level_lived_sideboard_worn", (-.33, -3.97, FLOOR), 180, role="fixture")
    yield Pose("diner-table", "level_lived_card_table_worn", (.28, -2.39, FLOOR + .0178044), role="fixture")
    yield Pose("diner-ceiling-bulb", "level_light_bare_bulb_worn", (.1, -3.21, 2.88), role="fixture")

    yield Pose("station-cover", "city-street-fuel-canopy", (2.64, 2.52, 0), role="canopy")
    yield Pose("station-pump", "city-street-fuel-pump", (2.64, 2.54, 0), role="pump")
    yield Pose("street-light", "detail-light-double", (-1.92, 3.75, 0), 90, 3, "street-fixture")
    yield Pose("front-bench", "detail-bench", (-4.02, .46, 0), -90, 2, "street-fixture")
    yield Pose("public-bin", "city-street-park-bin", (-4.04, -.62, 0), role="street-fixture")
    yield Pose("advertising-stack", "city-street-advertising-pile", (-3.93, -1.06, 0), -15, role="clutter")
    yield Pose("forecourt-refuse", "city-street-street-litter", (3.77, -1.36, 0), 18, role="clutter")
    yield Pose("service-dumpster", "detail-dumpster-open", (2.64, -3.86, 0), 180, 1.7, "street-fixture")
    yield Pose("front-strip-shrub-a", "tree-shrub", (-3.92, 1.99, 0), 27, 1.05, "planting")
    yield Pose("front-strip-shrub-b", "tree-pine-small", (-3.95, 1.04, 0), -17, 1.05, "planting")
    yield Pose("driveway-shrub-a", "tree-shrub", (4.0, -3.64, 0), 38, 1, "planting")
    yield Pose("driveway-shrub-b", "tree-pine-small", (4.0, -2.54, 0), 11, 1.1, "planting")


class ModelSources:
    def __init__(self, poses):
        registry = read_json(ROOT / "data/city-street-source-parts.json")
        self.street_source = {row["id"]: row for row in registry["parts"] if row["family"] == "kenney"}
        self.fixtures = {
            row["id"]: row for row in read_json(ROOT / "data/city-associated-furnishings.json")["assets"]
        }
        self.archive_path = ROOT / registry["sources"]["kenney"]["archive"]
        self.kenney_inputs = {}
        if digest(self.archive_path) != registry["sources"]["kenney"]["archive_sha256"]:
            raise ValueError("Kenney source archive differs from the measured source catalog")
        self.stage_kenney(poses)

    def stage_kenney(self, poses):
        stage = OUT / "kenney-source"
        stage.mkdir(parents=True, exist_ok=True)
        with ZipFile(self.archive_path) as archive:
            portable = [
                name for name in archive.namelist()
                if name.startswith("Models/GLB format/Textures/") and name.lower().endswith(".png")
            ]
            # Source GLBs refer to Textures/* relative to the GLB.
            texture_path = stage / "Textures"
            texture_path.mkdir(exist_ok=True)
            for name in portable:
                (texture_path / Path(name).name).write_bytes(archive.read(name))
            for ident in {p.model for p in poses}:
                if ident not in self.street_source and ident not in {
                    "road-asphalt-center", "road-asphalt-pavement", "grass"
                }:
                    continue
                member = f"Models/GLB format/{ident}.glb"
                raw = archive.read(member)
                source_hash = hashlib.sha256(raw).hexdigest()
                if ident in self.street_source:
                    if source_hash != self.street_source[ident]["sha256"]:
                        raise ValueError(f"Source model changed: {ident}")
                path = stage / f"{ident}.glb"
                path.write_bytes(lit_kenney_materials(raw))
                self.kenney_inputs[ident] = (path, source_hash)

    def resolve(self, ident):
        if ident.startswith("level_"):
            row = self.fixtures[ident]
            path = ROOT / row["path"]
            if row["license"] != "CC0-1.0" or digest(path) != row["source_sha256"]:
                raise ValueError(f"Wrong provenance for Beckenburg model {ident}")
            return path, {"license": "CC0-1.0", "source_path": row["source_path"],
                          "source_sha256": row["source_sha256"]}
        if ident in self.kenney_inputs:
            path, original_sha256 = self.kenney_inputs[ident]
            return path, {"license": "CC0-1.0", "source_path": f"Models/GLB format/{ident}.glb",
                          "source_sha256": original_sha256, "material_adjustment": "lit source base color"}
        if ident.startswith("city-street-"):
            family = "city-street-kit"
        elif ident.startswith("city-associated-"):
            family = "city-associated-kit"
        else:
            raise ValueError(f"Unregistered street module: {ident}")
        path = ROOT / "build/candidates" / family / ident / f"{ident}.glb"
        if not path.is_file():
            raise FileNotFoundError(path)
        return path, {"source_path": path.relative_to(ROOT).as_posix()}


def lit_kenney_materials(raw):
    """Convert copy-only unlit materials to lit base-color with UVs unchanged."""
    json_size, = struct.unpack_from("<I", raw, 12)
    encoded = json.loads(raw[20:20 + json_size])
    unlit = "KHR_materials_unlit"
    for key in ("extensionsUsed", "extensionsRequired"):
        if key in encoded:
            encoded[key] = [ext for ext in encoded[key] if ext != unlit]
            if not encoded[key]:
                del encoded[key]
    for material in encoded["materials"]:
        extensions = material.get("extensions", {})
        if unlit not in extensions:
            continue
        del extensions[unlit]
        if not extensions:
            del material["extensions"]
        pbr = material["pbrMetallicRoughness"]
        metal = "metal" in material.get("name", "").lower()
        pbr["metallicFactor"] = .2 if metal else 0
        pbr["roughnessFactor"] = .62 if metal else .88
    definition = json.dumps(encoded, separators=(",", ":")).encode("utf-8")
    definition += b" " * (-len(definition) % 4)
    suffix = raw[20 + json_size:]
    return (struct.pack("<4sIII4s", b"glTF", 2, 20 + len(definition) + len(suffix),
                        len(definition), b"JSON") + definition + suffix)


def remove_collapsed_foliage_faces(mesh):
    """Drop broken, subpixel-area source triangles without restyling the plant."""
    editable = bmesh.new()
    try:
        editable.from_mesh(mesh)
        collapsed = [face for face in editable.faces if face.calc_area() <= 1e-8]
        if collapsed:
            bmesh.ops.delete(editable, geom=collapsed, context="FACES_ONLY")
            editable.to_mesh(mesh)
            mesh.update()
        return len(collapsed)
    finally:
        editable.free()


def load_mesh_templates(scene, path, repair_foliage=False):
    before = set(scene.objects)
    bpy.ops.import_scene.gltf(filepath=str(path), merge_vertices=True)
    bpy.context.view_layer.update()
    imported = set(scene.objects) - before
    templates = [
        (obj.data, obj.matrix_world.copy(), is_glazing(obj))
        for obj in sorted(imported, key=lambda obj: obj.name) if obj.type == "MESH"
    ]
    if not templates:
        raise ValueError(f"No meshes in {path}")
    removed = 0
    if repair_foliage:
        removed = sum(remove_collapsed_foliage_faces(data) for data, _, _ in templates)
    for obj in imported:
        bpy.data.objects.remove(obj, do_unlink=True)
    return templates, removed


def assemble():
    scene = fresh_scene()
    root = bpy.data.objects.new(f"{ID}__ROOT", None)
    root["plot_id"] = PLOT_ID
    root["grid_m"] = 3
    scene.collection.objects.link(root)
    poses = list(layout())
    sources = ModelSources(poses)
    templates = {}
    placements = []
    for pose in poses:
        if pose.model not in templates:
            path, source = sources.resolve(pose.model)
            meshes, removed = load_mesh_templates(scene, path, pose.role == "planting")
            if removed:
                source = dict(source, collapsed_foliage_faces_removed=removed)
            templates[pose.model] = (meshes, digest(path), source)
        meshes, model_hash, source = templates[pose.model]
        mount = bpy.data.objects.new(pose.id, None)
        scene.collection.objects.link(mount)
        mount.parent = root
        mount.matrix_basis = pose.matrix()
        mount["demo_pose_id"] = pose.id
        mount["component_id"] = pose.model
        mount["demo_role"] = pose.role
        for index, (data, local_matrix, glazing) in enumerate(meshes):
            obj = bpy.data.objects.new(f"{pose.id}--{index + 1:02d}", data)
            scene.collection.objects.link(obj)
            obj.parent = mount
            obj.matrix_basis = local_matrix
            if glazing:
                obj["is_window_glazing"] = True
            obj["demo_pose_id"] = pose.id
            obj["demo_role"] = pose.role
        placements.append(dict(id=pose.id, model=pose.model, role=pose.role, input_sha256=model_hash,
                               location_z_up=pose.location, yaw_degrees=pose.yaw, scale=pose.scale, **source))
    bpy.context.preferences.filepaths.save_version = 0
    bpy.ops.file.pack_all()
    bpy.ops.wm.save_as_mainfile(filepath=str(OUT / f"{ID}-source.blend"))
    bpy.ops.export_scene.gltf(filepath=str(EXPORT), export_format="GLB",
                             export_extras=True, export_animations=False)
    return placements


def route_review(collider, key, x0, y0, x1, y1, width, heights):
    forward = Vector((x1 - x0, y1 - y0, 0))
    distance = forward.length
    forward.normalize()
    tangent = Vector((-forward.y, forward.x, 0))
    samples = 0
    floor_samples = 0
    steps = math.ceil(distance / .15)
    for sideways in (-width / 2, 0, width / 2):
        start = Vector((x0, y0, 0)) + tangent * sideways
        for z in heights:
            start.z = z
            hit, _, _, _ = collider.ray_cast(start, forward, distance)
            if hit is not None:
                raise ValueError(f"{key} blocked at {tuple(hit)}")
            samples += 1
        for step in range(steps + 1):
            point = start + forward * (step / steps * distance)
            point.z = .22
            found, _, _, _ = collider.ray_cast(point, (0, 0, -1), .24)
            expected = (FLOOR if key == "diner" and point.y <= -1.5001 else 0)
            if found is None or (abs(found.z - expected) > .003 and abs(point.y + 1.5) > .004):
                raise ValueError(f"{key} floor not supported at {tuple(point)}")
            floor_samples += 1
    return {"sampled_width_m": width, "sampled_height_max_m": max(heights),
            "horizontal_rays": samples, "floor_rays": floor_samples,
            "plan_points": [[x0, y0], [x1, y1]]}


def review(placements):
    scene = fresh_scene(EXPORT)
    objects = mesh_objects(scene)
    limits = next(item["bounds_z_up"] for item in read_json(ROOT / "data/construction-plots.json")
                  ["allowed_sizes"] if item["id"] == PLOT_ID)
    measured = bounds(objects)
    intended = [[-4.5, -4.5, 0], [4.5, 4.5, 10]]
    for axis in range(3):
        for allowed in (limits, intended):
            if (measured[0][axis] < allowed[0][axis] - .0001
                    or measured[1][axis] > allowed[1][axis] + .0001):
                raise ValueError(f"{ID} exceeds intended/allowed bounds: {measured}")
    grouped = {}
    for obj in objects:
        grouped.setdefault(obj.get("demo_pose_id"), []).append(obj)
    collision = tree([obj for obj in objects if not is_glazing(obj)])
    routes = {
        "diner": route_review(collision, "diner", -3, 3.38, -3, -2.93, 1.0, (.15,.94,1.7,2.16)),
        "fuel": route_review(collision, "fuel", -.74, 2.54, 2.07, 2.54, .9, (.075,.94,1.7,2.13)),
    }
    bounds_by_role = {ident: bounds(grouped[ident]) for ident in
                      ("station-cover", "station-pump", "diner-sign", "diner-entrance-awning", "diner-table")}
    pump = bounds_by_role["station-pump"]
    overhead, _, _, _ = collision.ray_cast((2.64, 2.54, 1.72), (0,0,1), 1.19)
    if overhead is None or overhead.z < 2.34 or pump[1][2] >= overhead.z:
        raise ValueError("Fuel pump does not have unobstructed overhead clearance under the canopy")
    for x in (2.64 - 1.31, 2.64 + 1.31):
        for y in (2.52 - 1.31, 2.52 + 1.31):
            support, _, _, _ = collision.ray_cast((x, y, .20), (0,0,-1), .15)
            if support is None or not .12 < support.z < .16:
                raise ValueError("Fuel canopy footing is missing beneath column")
    facade_y = -1.5
    for label in ("diner-sign", "diner-entrance-awning"):
        if abs(bounds_by_role[label][0][1] - facade_y) > .025:
            raise ValueError(f"{label} loses contact with its facade")
    glazing = [obj for obj in objects if is_glazing(obj)]
    diner_window = [obj for obj in glazing if obj.get("demo_pose_id") == "diner-window"]
    if not diner_window:
        raise ValueError("Diner storefront window has no independent pane")
    hit, _, _, _ = collision.ray_cast((0,-1.25,1.60), (0,-1,0), .45)
    pane, _, _, _ = tree(diner_window).ray_cast((0,-1.25,1.60), (0,-1,0), .45)
    if hit is not None or pane is None:
        raise ValueError("Diner storefront window is blocked or missing its pane")
    # With inwards masonry thickness, short side returns should touch front
    # and back caps without intersecting them or leaving diagonal seams.
    corner_checks = 0
    for side in ("diner-west-wall", "diner-east-wall"):
        side_bounds = bounds(grouped[side])
        for adjacent, corner, face in (("diner-door", 1, 0), ("diner-entry-back", 0, 1)):
            other = bounds(grouped[adjacent])
            if abs(side_bounds[corner][1] - other[face][1]) > .0001:
                raise ValueError(f"Side return {side} leaves a corner gap or intersects {adjacent}")
            corner_checks += 1
    inspection_input = dict(id=ID, category="construction-assembly", path=str(EXPORT))
    inspection = inspect(inspection_input)
    write_json(OUT / "inspection.json", inspection)
    write_json(OUT / "authored-contract.json",
               dict(id=ID, plot_id=PLOT_ID, path=EXPORT.relative_to(ROOT).as_posix(),
                    category="construction-assembly", placement_kind="plot-assembly",
                    organic=False, continuous_surfaces=[], isolated_atlas_cells=False,
                    ground_level_m=0, nominal_layout_m=[9, 9], placement=placements))
    report = {"id": ID, "asset_sha256": digest(EXPORT), "plot_id": PLOT_ID,
              "actual_bounds_z_up_m": measured, "routes": routes, "fuel_headroom_m": round(overhead.z, 4),
              "fuel_footing_checks": 4, "storefront_glazing_independent": True,
              "diner_wall_corner_checks": corner_checks,
              "selected_pose_bounds_z_up_m": bounds_by_role, "triangles": inspection["triangles"],
              "uv_coverage": inspection["uv_coverage"], "textured_fraction": inspection["textured_fraction"]}
    write_json(OUT / "street-clearance-review.json", report)
    print("CITY_STREET_DEMO", json.dumps(report), flush=True)


def render():
    evidence = render_export(EXPORT, PREVIEWS, close_target=(-.02, -.25, .95),
                             resolution=(1120, 900), front_positive_y=True)
    scene = bpy.context.scene
    camera = scene.camera
    scene.render.resolution_x = 1300
    scene.render.resolution_y = 800
    scene.cycles.samples = 14
    for label, direction, target, scale in (
        ("street-eye-level", (-.32, 1, .16), (-.08, -.47, 1.44), 11.24),
        ("diner-entry", (-.34, 1, .25), (-2.12, -1.42, 1.40), 5.85),
        ("fuel-stop", (.34, 1, .46), (2.59, 2.13, 1.34), 4.55),
    ):
        target = Vector(target)
        camera.location = target + Vector(direction) * 14
        camera.rotation_euler = (target - camera.location).to_track_quat("-Z", "Y").to_euler()
        camera.data.ortho_scale = scale
        output = PREVIEWS / (label + ".png")
        scene.render.filepath = str(output)
        bpy.ops.render.render(write_still=True)
        evidence[label] = {"path": output.relative_to(ROOT).as_posix(), "sha256": digest(output)}
    write_json(OUT / "render-evidence.json", {"asset_sha256": digest(EXPORT), "renders": evidence})


if __name__ == "__main__":
    placement = assemble()
    review(placement)
    render()
