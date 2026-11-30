"""Assemble, reimport and prove a furnished two-family city corner on plot-10.

Run with Blender after the associated kit and the CC0 furnishing registry have
been staged. All demo geometry comes from the component GLBs. Preview grounds,
lights, and cutaway visibility changes stay outside the assembly export.
"""
from dataclasses import dataclass
import hashlib
import json
import math
from pathlib import Path
import struct
import sys

import bpy
from bpy_extras.object_utils import world_to_camera_view
from mathutils import Matrix, Vector
from mathutils.bvhtree import BVHTree

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tools'))
from inspect_structure_quality import inspect
from structure_art import render_export

ID = 'city-associated-demo'
OUT = ROOT / 'build/candidates' / ID
PREVIEW = ROOT / 'previews/city-sections/associated-demo'
EXPORT = OUT / f'{ID}.glb'
FURNISHINGS = ROOT / 'data/city-associated-furnishings.json'
CIVIC = 'city-associated-civic-brick'
WORKSHOP = 'city-associated-workshop-steel'
FLOOR_HEIGHT = .12
DOOR_CLEAR_WIDTH = .80
CEILING_HEIGHT = 2.88
LAYOUT_BOUNDS = ((-5, -5, 0), (5, 5, 10))
ROUTE = ((-1.5, 2.95), (-1.5, -1.5), (1.5, -1.5), (1.5, 2.95))


@dataclass(frozen=True)
class Pose:
    id: str
    model: str
    center: tuple
    degrees: float = 0
    role: str = 'wall'

    @property
    def transform(self):
        return (Matrix.Translation(self.center) @
                Matrix.Rotation(math.radians(self.degrees), 4, 'Z'))


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def relative(path):
    return path.relative_to(ROOT).as_posix()


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def write(path, record):
    path.write_text(json.dumps(record, indent=2) + '\n', encoding='utf-8')


def poses():
    for room, family, x, y in (
        ('reception', CIVIC, -1.5, 1.5),
        ('store', CIVIC, -1.5, -1.5),
        ('workshop', WORKSHOP, 1.5, -1.5),
    ):
        for role in ('floor', 'roof'):
            yield Pose(f'{room}-{role}', f'{family}-{role}', (x, y, 0), role=role)

    yield Pose('reception-street-door', f'{CIVIC}-wall-door', (-1.5, 3, 0))
    yield Pose('reception-west-return', f'{CIVIC}-wall-return', (-3, 1.5, 0), 90)
    # The wall end seats 0.18 m inboard of the full-width street wall.
    yield Pose('reception-court-window', f'{CIVIC}-wall-window', (0, 1.32, 0), -90)
    yield Pose('store-entry-partition', f'{CIVIC}-partition', (-1.5, 0, 0))
    # One 3 m wall plus a 2.64 m return fill this 5.64 m side between end walls.
    yield Pose('store-west-window', f'{CIVIC}-wall-window', (-3, -1.32, 0), 90)
    yield Pose('store-south-wall', f'{CIVIC}-wall', (-1.5, -3, 0), 180)
    yield Pose('workshop-shared-door', f'{WORKSHOP}-partition', (0, -1.5, 0), 90)
    yield Pose('workshop-court-door', f'{WORKSHOP}-wall-door', (1.5, 0, 0))
    yield Pose('workshop-east-return', f'{WORKSHOP}-wall-return', (3, -1.5, 0), -90)
    yield Pose('workshop-south-window', f'{WORKSHOP}-wall-window', (1.5, -3, 0), 180)

    yield Pose('canopy-floor', f'{WORKSHOP}-floor', (1.5, 1.5, 0), role='floor')
    yield Pose('open-covered-bay', 'city-section-b-covered',
               (1.5, 1.5, FLOOR_HEIGHT), role='canopy')

    yield Pose('civic-sideboard', 'level_lived_sideboard_worn',
               (-2.53, 1.55, FLOOR_HEIGHT), 90, 'fixture')
    yield Pose('civic-shelf', 'level_lived_shelf_worn',
               (-1.48, -2.57, FLOOR_HEIGHT), 180, 'fixture')
    yield Pose('industrial-bench', 'level_workbench_worn',
               (1.38, -2.44, FLOOR_HEIGHT), 180, 'fixture')
    yield Pose('industrial-radiator', 'level_radiator_worn',
               (2.64, -1.54, FLOOR_HEIGHT), -90, 'fixture')


def source(pose, fixtures):
    if pose.role == 'fixture':
        fixture = fixtures[pose.model]
        path = ROOT / fixture['path']
        if (fixture['license'] != 'CC0-1.0' or fixture['mount'] != 'floor'
                or digest(path) != fixture['source_sha256']):
            raise ValueError(f'Source furnishing contract changed: {pose.model}')
        return path, fixture
    parent = ('city-associated-kit' if pose.model.startswith('city-associated-')
              else 'city-sections')
    path = ROOT / 'build/candidates' / parent / pose.model / (pose.model + '.glb')
    return path, {}


def fresh_scene(path=None):
    bpy.ops.wm.read_factory_settings(use_empty=True)
    bpy.context.scene.unit_settings.system = 'METRIC'
    if path:
        bpy.ops.import_scene.gltf(filepath=str(path))
    bpy.context.view_layer.update()
    return bpy.context.scene


def assemble():
    scene = fresh_scene()
    registry = read(FURNISHINGS)
    fixtures = {item['id']: item for item in registry['assets']}
    root = bpy.data.objects.new(f'{ID}__ROOT', None)
    root['plot_id'] = 'plot-10'
    root['grid_m'] = 3
    scene.collection.objects.link(root)
    placements = []
    for pose in poses():
        path, fixture = source(pose, fixtures)
        before = set(scene.objects)
        bpy.ops.import_scene.gltf(filepath=str(path), merge_vertices=True)
        bpy.context.view_layer.update()
        imported = sorted(set(scene.objects) - before, key=lambda obj: obj.name)
        pose_root = bpy.data.objects.new(pose.id, None)
        scene.collection.objects.link(pose_root)
        pose_root.parent = root
        pose_root.matrix_basis = pose.transform
        pose_root['demo_pose_id'] = pose.id
        pose_root['component_id'] = pose.model
        pose_root['demo_role'] = pose.role
        meshes = [obj for obj in imported if obj.type == 'MESH']
        if not meshes:
            raise ValueError(f'No geometry in {path}')
        for index, obj in enumerate(meshes):
            component_matrix = obj.matrix_world.copy()
            obj.parent = pose_root
            obj.matrix_parent_inverse = Matrix.Identity(4)
            obj.matrix_basis = component_matrix
            obj['demo_pose_id'] = pose.id
            obj['demo_role'] = pose.role
            obj.name = f'{pose.id}--{index + 1:02d}'
        for obj in imported:
            if obj.type != 'MESH':
                bpy.data.objects.remove(obj, do_unlink=True)
        record = {'id': pose.id, 'component_id': pose.model, 'role': pose.role,
                  'path': relative(path), 'sha256': digest(path), 'scale': 1,
                  'origin_z_up_m': pose.center, 'yaw_z_degrees': pose.degrees}
        if fixture:
            record.update(source_project=registry['source_project'],
                          source_commit=registry['source_commit'], license=fixture['license'],
                          source_path=fixture['source_path'])
        placements.append(record)

    OUT.mkdir(parents=True, exist_ok=True)
    bpy.context.preferences.filepaths.save_version = 0
    bpy.ops.file.pack_all()
    bpy.ops.wm.save_as_mainfile(filepath=str(OUT / f'{ID}-source.blend'))
    bpy.ops.export_scene.gltf(filepath=str(EXPORT), export_format='GLB',
                             export_extras=True, export_animations=False)
    return placements


def mesh_objects(scene):
    return [obj for obj in scene.objects if obj.type == 'MESH']


def is_glazing(obj):
    if obj.get('is_window_glazing') or obj.get('is_glazing'):
        return True
    return bool(obj.data.materials) and all(
        mat and ('glaz' in mat.name.lower() or 'glass' in mat.name.lower())
        for mat in obj.data.materials)


def tree(objects):
    vertices, faces = [], []
    for obj in objects:
        offset = len(vertices)
        vertices.extend(obj.matrix_world @ v.co for v in obj.data.vertices)
        faces.extend(tuple(offset + i for i in face.vertices)
                     for face in obj.data.polygons)
    return BVHTree.FromPolygons(vertices, faces)


def bounds(objects):
    points = [obj.matrix_world @ v.co for obj in objects for v in obj.data.vertices]
    return [[round(measure(p[axis] for p in points), 5) for axis in range(3)]
            for measure in (min, max)]


def route_check(collider):
    rays = 0
    floor_rays = 0
    heights = (FLOOR_HEIGHT + .03, .95, 1.68, FLOOR_HEIGHT + 2.04)
    for (x0, y0), (x1, y1) in zip(ROUTE, ROUTE[1:]):
        forward = Vector((x1 - x0, y1 - y0, 0))
        length = forward.length
        forward.normalize()
        tangent = Vector((-forward.y, forward.x, 0))
        for offset in (-DOOR_CLEAR_WIDTH / 2, 0, DOOR_CLEAR_WIDTH / 2):
            start = Vector((x0, y0, 0)) + tangent * offset
            for h in heights:
                start.z = h
                hit, _, _, _ = collider.ray_cast(start, forward, length)
                if hit is not None:
                    raise ValueError(f'Corridor is blocked at {tuple(hit)}')
                rays += 1
            steps = math.ceil(length / .15)
            for i in range(steps + 1):
                point = start + forward * (length * i / steps)
                point.z = FLOOR_HEIGHT + .30
                result, _, _, _ = collider.ray_cast(point, (0, 0, -1), .45)
                if result is None or abs(result.z - FLOOR_HEIGHT) > .006:
                    raise ValueError(f'Missing or uneven corridor floor below {tuple(point)}')
                floor_rays += 1
    # Prove the outer street threshold separately, across the assembled envelope.
    for x in (-1.90, -1.50, -1.10):
        for z in heights:
            hit, _, _, _ = collider.ray_cast((x, 3.25, z), (0, -1, 0), .65)
            if hit is not None:
                raise ValueError(f'Street entrance is blocked at {tuple(hit)}')
            rays += 1
    return {'clear_width_sampled_m': DOOR_CLEAR_WIDTH, 'clear_height_sampled_m': 2.04,
            'route_points_xy_m': ROUTE, 'horizontal_rays': rays, 'floor_rays': floor_rays}


def aperture_check(collider, objects):
    openings = {
        'store-west-window': ((-3.20, -1.32, 1.56), (1, 0, 0)),
        'reception-court-window': ((.20, 1.32, 1.56), (-1, 0, 0)),
        'workshop-south-window': ((1.5, -3.20, 1.56), (0, 1, 0)),
    }
    panes = [obj for obj in objects if is_glazing(obj)]
    if len(panes) != len(openings):
        raise ValueError(f'Expected three exported, separately removable windows, got {len(panes)}')
    pane_tree = tree(panes)
    raw = EXPORT.read_bytes()
    chunk_bytes = struct.unpack_from('<I', raw, 12)[0]
    gltf = json.loads(raw[20:20 + chunk_bytes])
    blended_poses = set()
    for node in gltf['nodes']:
        label = node.get('extras', {}).get('demo_pose_id')
        if label not in openings or 'mesh' not in node:
            continue
        mesh = gltf['meshes'][node['mesh']]
        if all(gltf['materials'][p['material']].get('alphaMode') == 'BLEND'
               for p in mesh['primitives']):
            blended_poses.add(label)
    if blended_poses != set(openings):
        raise ValueError(f'Exported window alpha blending incomplete: {blended_poses}')
    for label, (point, normal) in openings.items():
        solid, _, _, _ = collider.ray_cast(point, normal, .44)
        found, _, _, _ = pane_tree.ray_cast(point, normal, .44)
        if solid is not None or found is None:
            raise ValueError(f'Window opening or glazing missing: {label}')
    return list(openings)


def geometry_review(placements):
    scene = fresh_scene(EXPORT)
    objects = mesh_objects(scene)
    measured = bounds(objects)
    for axis in range(3):
        if (measured[0][axis] < LAYOUT_BOUNDS[0][axis] - .0001
                or measured[1][axis] > LAYOUT_BOUNDS[1][axis] + .0001):
            raise ValueError(f'Assembly outside plot-10, bounds {measured}')

    collider = tree([obj for obj in objects if not is_glazing(obj)])
    route = route_check(collider)
    windows = aperture_check(collider, objects)
    overhead = {}
    for label, center in (('reception', (-1.5, 1.5)), ('store', (-1.5, -1.5)),
                          ('workshop', (1.5, -1.5)), ('canopy', (1.5, 1.5))):
        hit, _, _, _ = collider.ray_cast((*center, 2.30), (0, 0, 1), .8)
        if hit is None or hit.z < 2.45:
            raise ValueError(f'Missing ceiling height/cover above {label}')
        if label != 'canopy' and abs(hit.z - CEILING_HEIGHT) > .002:
            raise ValueError(f'Indoor ceiling misses 2.88 m plane in {label}')
        overhead[label] = round(hit.z, 3)
    for record in placements:
        if record['role'] != 'fixture':
            continue
        meshes = [o for o in objects if o.get('demo_pose_id') == record['id']]
        record['measured_bounds_z_up_m'] = bounds(meshes)
        if abs(record['measured_bounds_z_up_m'][0][2] - FLOOR_HEIGHT) > .002:
            raise ValueError(f"Fixture is not on the interior floor: {record['id']}")
    return {'measured_bounds_z_up_m': measured, 'route': route,
            'see_through_glazing': windows, 'overhead_clearance_z_m': overhead}


def render_additional(only=None):
    scene = fresh_scene(EXPORT)
    camera_data = bpy.data.cameras.new('Assembly review')
    camera = bpy.data.objects.new('Assembly review', camera_data)
    scene.collection.objects.link(camera)
    scene.camera = camera
    camera.data.clip_start = .025

    bpy.ops.mesh.primitive_plane_add(size=200, location=(0, 0, -.02))
    ground = bpy.data.materials.new('Review ground')
    ground.diffuse_color = (.18, .20, .20, 1)
    bpy.context.object.data.materials.append(ground)

    world = bpy.data.worlds.new('Cloudy urban daylight')
    world.use_nodes = True
    node = world.node_tree.nodes.get('Background')
    node.inputs['Color'].default_value = (.61, .70, .81, 1)
    node.inputs['Strength'].default_value = .45
    scene.world = world
    for location, energy, size in (
        ((5, 7, 10), 1600, 8), ((-5, 3, 5), 440, 5), ((3, -5, 6), 650, 7),
    ):
        bpy.ops.object.light_add(type='AREA', location=location)
        light = bpy.context.object
        light.data.energy = energy
        light.data.size = size
        light.rotation_euler = (-light.location).to_track_quat('-Z', 'Y').to_euler()
    bpy.ops.object.light_add(type='AREA', location=(1.12, .95, 2.20))
    eye_fill = bpy.context.object
    eye_fill.data.energy = 30
    eye_fill.data.size = .8
    eye_fill.rotation_euler = Vector((.20, -1, -.34)).to_track_quat('-Z', 'Y').to_euler()

    scene.render.engine = 'CYCLES'
    scene.cycles.samples = 18
    scene.cycles.use_denoising = True
    scene.view_settings.view_transform = 'AgX'
    scene.render.resolution_x = 1440
    scene.render.resolution_y = 970
    scene.render.resolution_percentage = 100
    scene.render.image_settings.file_format = 'PNG'
    evidence = {}
    for name, position, target, view_type, size, remove_roofs in (
        ('furnished-cutaway', (7, -9, 14), (0, 0, .88), 'ORTHO', 10.6, True),
        ('workshop-entry', (1.32, 2.75, 1.60), (1.50, -.82, 1.39), 'PERSP', 23, False),
    ):
        if only and name != only:
            continue
        for obj in mesh_objects(scene):
            obj.hide_render = remove_roofs and obj.get('demo_role') == 'roof'
        eye_fill.hide_render = name != 'workshop-entry'
        camera.location = position
        camera.rotation_euler = (Vector(target) - camera.location).to_track_quat('-Z', 'Y').to_euler()
        camera.data.type = view_type
        if view_type == 'ORTHO':
            camera.data.ortho_scale = size
            bpy.context.view_layer.update()
            projected = [world_to_camera_view(scene, camera, obj.matrix_world @ Vector(corner))
                         for obj in mesh_objects(scene)
                         if obj.get('demo_pose_id') and not obj.hide_render
                         for corner in obj.bound_box]
            extent = 2 * max(max(abs(p.x - .5), abs(p.y - .5)) for p in projected)
            camera.data.ortho_scale *= max(1., extent * 1.14)
        else:
            camera.data.lens = size
        path = PREVIEW / (name + '.png')
        scene.render.filepath = str(path)
        bpy.ops.render.render(write_still=True)
        evidence[name] = {'path': relative(path), 'sha256': digest(path)}
    return evidence


def inspect_for_gate():
    policy = read(ROOT / 'data/structure-quality-policy.json')
    references = policy['reference_sources']
    candidate = {'id': ID, 'category': 'assembly', 'path': relative(EXPORT)}
    records = [inspect(record) for record in [*references, candidate]]
    write(OUT / 'standard-inspection.json', records)
    write(OUT / 'continuity-contract.json', {
        ID: {'plot_id': 'plot-10', 'placement_kind': 'assembly', 'organic': False,
             'continuous_surfaces': [], 'purpose': 'Example of independent assembled kit parts'},
    })


def main():
    args = sys.argv[sys.argv.index('--') + 1:] if '--' in sys.argv else []
    if args == ['--refresh-cutaway']:
        evidence = read(OUT / 'assembly-evidence.json')
        if evidence['asset_sha256'] != digest(EXPORT):
            raise ValueError('Cannot update images against a changed GLB')
        evidence['renders'].update(render_additional('furnished-cutaway'))
        write(OUT / 'assembly-evidence.json', evidence)
        write(OUT / 'render-evidence.json',
              {'asset_sha256': evidence['asset_sha256'], 'renders': evidence['renders']})
        return
    if args:
        raise ValueError(f'Unknown arguments: {args}')
    placements = assemble()
    verified = geometry_review(placements)
    inspect_for_gate()
    views = render_export(EXPORT, PREVIEW, resolution=(1152, 880), front_positive_y=True)
    views.update(render_additional())
    write(OUT / 'render-evidence.json', {'asset_sha256': digest(EXPORT), 'renders': views})
    evidence = {'id': ID, 'plot_id': 'plot-10', 'grid_m': 3,
                'asset': relative(EXPORT), 'asset_sha256': digest(EXPORT),
                'source': relative(OUT / f'{ID}-source.blend'), 'placements': placements,
                'verification': verified, 'renders': views}
    write(OUT / 'assembly-evidence.json', evidence)
    print(f'PASS: {len(placements)} exact placed modules and fixtures, '
          f'{verified["route"]["horizontal_rays"]} route rays, '
          f'{verified["route"]["floor_rays"]} floor rays. '
          f'{relative(OUT / "assembly-evidence.json")}', flush=True)


if __name__ == '__main__':
    main()
