"""Render a real seeded city placement export in Blender for layout review.

Run from Blender with -- [placements.json]. The city mesh and instance transforms
come from the engine export and the committed CC0 kit. This is a Blender study,
so the camera, light, and color management differ from the game renderer.
"""
import argparse
import json
import math
import re
import sys
import zipfile
from collections import Counter, defaultdict
from pathlib import Path

import bpy
from mathutils import Matrix, Vector


ROOT = Path(__file__).resolve().parents[1]
ARCHIVE = ROOT / 'assets/game/kenney/retro-urban-kit-2.0.zip'
SOURCE_PREFIX = 'Models/GLB format/'
CACHE = ROOT / 'build/candidates/city-runtime-source'
PREVIEW = ROOT / 'previews/city-sections/runtime-layout'
MASK = re.compile(r'city-wall-([ab])-([1-7]|door)(?:-([1-7]))?')
NORTH_EAST_SOUTH_WEST = ((0, -1), (1, 0), (0, 1), (-1, 0))


def arguments():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('placements', default='build/test-visuals/city-runtime-placements.json',
                        nargs='?')
    parser.add_argument('--output', type=Path, default=PREVIEW)
    parser.add_argument('--views', nargs='+', choices=('district', 'street', 'interior'),
                        default=['district', 'street', 'interior'])
    return parser.parse_args(sys.argv[sys.argv.index('--') + 1:] if '--' in sys.argv else [])


def xyz(x, ground_y, height=0):
    # Match the runtime X/Z ground plane after the GLB importer's Y-up to Z-up conversion.
    return Vector((x, -ground_y, height))


def load_kit(required):
    templates = {}
    gltf_dir = CACHE / 'Textures'
    gltf_dir.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(ARCHIVE) as kit:
        members = set(kit.namelist())
        for entry in sorted(members):
            if entry.startswith(SOURCE_PREFIX + 'Textures/') and entry.endswith('.png'):
                (gltf_dir / Path(entry).name).write_bytes(kit.read(entry))
        for name in sorted(required):
            entry = SOURCE_PREFIX + name + '.glb'
            if entry not in members:
                continue
            path = CACHE / (name + '.glb')
            path.write_bytes(kit.read(entry))
            before = set(bpy.context.scene.objects)
            bpy.ops.import_scene.gltf(filepath=str(path))
            bpy.context.view_layer.update()
            imported = set(bpy.context.scene.objects) - before
            templates[name] = [(o.data, o.matrix_world.copy()) for o in imported if o.type == 'MESH']
            for o in imported:
                bpy.data.objects.remove(o, do_unlink=True)
    return templates


def light_kit_materials():
    """Preserve the source pixels while allowing cast shadows to reveal the layout."""
    for material in bpy.data.materials:
        if not material.use_nodes:
            continue
        nodes = material.node_tree.nodes
        links = material.node_tree.links
        image = next((n for n in nodes if n.type == 'TEX_IMAGE' and n.image
                      and n.image.colorspace_settings.name != 'Non-Color'), None)
        if not image:
            continue
        if not image.image.size[0]:
            image.image.reload()
        if not image.image.size[0]:
            raise RuntimeError(f'Missing source pixels for {material.name}')
        image.interpolation = 'Closest'
        output = next(n for n in nodes if n.type == 'OUTPUT_MATERIAL')
        principled = next((n for n in nodes if n.type == 'BSDF_PRINCIPLED'), None)
        if principled is None:
            principled = nodes.new('ShaderNodeBsdfPrincipled')
        links.new(image.outputs['Color'], principled.inputs['Base Color'])
        links.new(principled.outputs['BSDF'], output.inputs['Surface'])
        # Preserve explicit alpha maps for any source card meshes.
        if any(link.from_socket == image.outputs['Alpha'] for link in links):
            links.new(image.outputs['Alpha'], principled.inputs['Alpha'])
        principled.inputs['Roughness'].default_value = .88


def make_mesh(name, polygons, materials):
    vertices = []
    faces = []
    uvs = []
    slots = []
    for polygon, slot in polygons:
        # A crop along a triangle corner can produce a zero-area sliver.
        for i in range(1, len(polygon) - 1):
            triangle = polygon[0], polygon[i], polygon[i + 1]
            a, b, c = (Vector(v[:3]) for v in triangle)
            if (b - a).cross(c - a).length_squared < 1e-15:
                continue
            start = len(vertices)
            faces.append((start, start + 1, start + 2))
            slots.append(slot)
            for row in triangle:
                vertices.append(row[:3])
                uvs.append(row[3:5])
    if not faces:
        raise ValueError(f'No renderable faces for {name}')
    mesh = bpy.data.meshes.new(name)
    mesh.from_pydata(vertices, [], faces)
    for material in materials:
        mesh.materials.append(material)
    uv_layer = mesh.uv_layers.new()
    for face, slot in zip(mesh.polygons, slots):
        face.material_index = slot
        for loop in face.loop_indices:
            uv_layer.data[loop].uv = uvs[mesh.loops[loop].vertex_index]
    mesh.update()
    return [(mesh, Matrix.Identity(4))]


def material_for(texture, materials):
    if texture in materials:
        return materials[texture]
    material = bpy.data.materials.new(texture or 'Source material')
    material.use_nodes = True
    shader = material.node_tree.nodes.get('Principled BSDF')
    shader.inputs['Roughness'].default_value = .88
    if texture:
        image = material.node_tree.nodes.new('ShaderNodeTexImage')
        image.image = bpy.data.images.load(str(CACHE / 'Textures' / Path(texture).name),
                                           check_existing=True)
        image.interpolation = 'Closest'
        material.node_tree.links.new(image.outputs['Color'], shader.inputs['Base Color'])
    materials[texture] = material
    return material


def exact_mesh(name, faces, materials):
    keys = list(dict.fromkeys(face.get('texture') for face in faces))
    polygons = []
    for face in faces:
        points = [(x, -z, y, u, 1 - v) for x, y, z, u, v in face['vertices']]
        polygons.append((points, keys.index(face.get('texture'))))
    return make_mesh(name, polygons, [material_for(key, materials) for key in keys])


def footprint(plot):
    return plot['x'], plot['y'], plot['x'] + plot['width'], plot['y'] + plot['height']


def distance(x, y, row):
    return math.hypot(x - row['x'], y - row['y'])


def floor_tile(x, y):
    return math.floor(x), math.floor(y)


def wall_side(panel):
    return NORTH_EAST_SOUTH_WEST[round(panel['heading'] / (math.pi / 2)) % 4]


def wall_footprints(panels):
    solid = set()
    for row, match in panels:
        _, shape, rim = match.groups()
        mask = int(rim or 5) if shape == 'door' else int(shape)
        nx, ny = wall_side(row)
        for i in range(3):
            if mask & (1 << i):
                x = row['x'] - nx * .1 - ny * (i - 1)
                y = row['y'] - ny * .1 + nx * (i - 1)
                solid.add(floor_tile(x, y))
    return solid


def path_clear(predicate, x, y, target_x, target_y):
    steps = max(1, math.ceil(math.hypot(x - target_x, y - target_y) / .15))
    return all(predicate(floor_tile(x + (target_x - x) * i / steps,
                                    y + (target_y - y) * i / steps))
               for i in range(steps + 1))


def cameras(data):
    placements, plots = data['placements'], data['plots']
    trucks = [p for p in placements if p['model'].startswith('truck-')]
    upper = [p for p in placements if p.get('heightOffset', 0) >= 3
             and p['model'].endswith('-open')]
    panels = [(p, m) for p in placements if (m := MASK.fullmatch(p['model']))]
    doors = [p for p, match in panels if match.group(2) == 'door']
    occupied = wall_footprints(panels)
    land = {}
    for plot in plots:
        left, top, right, bottom = map(int, footprint(plot))
        land.update({(x, y): plot for x in range(left, right) for y in range(top, bottom)})
    asphalt = {floor_tile(p['x'], p['y']) for p in placements
               if p['model'].startswith('road-asphalt-')}
    streets = asphalt - land.keys()
    max_x = max(p['x'] for p in placements)
    max_y = max(p['y'] for p in placements)
    candidates = []
    for plot in plots:
        left, top, right, bottom = footprint(plot)
        cx, cy = (left + right) / 2, (top + bottom) / 2
        if min(cx, cy, max_x - cx, max_y - cy) < 37:
            continue
        nearby = {p.get('category') for p in plots
                  if distance(cx, cy, p) < 23}
        with_trucks = sum(distance(cx, cy, truck) < 22 for truck in trucks)
        close_doors = sum(distance(cx, cy, door) < 16 for door in doors)
        terraces = sum(distance(cx, cy, section) < 22 for section in upper)
        score = (len(nearby) * 5 + min(6, with_trucks) * 2 +
                 min(8, close_doors) + min(5, terraces))
        candidates.append((score, cx, cy))
    _, center_x, center_y = max(candidates, default=(0, max_x / 2, max_y / 2))

    # Use the exported panel's outward side and only stand on the real public road.
    # Safe-looking pavement within another parcel can hide the doorway behind a wall.
    approaches = []
    for door in doors:
        x, y = door['x'], door['y']
        nx, ny = wall_side(door)
        if floor_tile(x + nx * .1, y + ny * .1) not in streets:
            continue
        plot = land[floor_tile(x - nx * .1, y - ny * .1)]
        truck_range = min((distance(x, y, truck) for truck in trucks), default=40)
        district_range = math.hypot(x - center_x, y - center_y)
        score = -district_range * .12 - min(truck_range, 40) * .21
        if plot.get('category', '').lower() == 'safe':
            score += 2
        for tangent in (4, -4, 2.5, -2.5):
            camera_x, camera_y = x + nx * 4.7 - ny * tangent, y + ny * 4.7 + nx * tangent
            if path_clear(streets.__contains__, camera_x, camera_y,
                          x + nx * .1, y + ny * .1):
                approaches.append((score, abs(tangent), x, y, nx, ny, camera_x, camera_y))
    if approaches:
        _, _, door_x, door_y, nx, ny, camera_x, camera_y = max(approaches)
    else:
        # Legacy layouts can supply wider apertures without a derived doorway model.
        # Pick an actual walkable asphalt tile, never a pose inside a solid parcel.
        roads = [p for p in placements if p['model'].startswith('road-asphalt-center')]
        if not roads:
            raise ValueError('No aperture or source asphalt tile for a street view')
        road = min(roads, key=lambda p: distance(center_x, center_y, p))
        door_x, door_y, nx, ny = road['x'], road['y'], 1, 0
        camera_x, camera_y = door_x + 4.7, door_y + 4
    result = {
        'district': (xyz(center_x + 30, center_y + 34, 48),
                     xyz(center_x, center_y, 2), 56.0),
        'street': (xyz(camera_x, camera_y, 1.8),
                   xyz(door_x - nx * .3, door_y - ny * .3, 2.05), 28.0),
    }
    if approaches:
        plot = land[floor_tile(door_x - nx * .1, door_y - ny * .1)]
        def interior_tile(tile):
            return land.get(tile) is plot and tile not in occupied
        for depth, tangent in ((3.8, 1.2), (3.8, -1.2), (3.5, 0), (2.4, 0)):
            x = door_x - nx * depth - ny * tangent
            y = door_y - ny * depth + nx * tangent
            if path_clear(interior_tile, x, y, door_x - nx * .1, door_y - ny * .1):
                result['interior'] = (xyz(x, y, 1.66),
                                      xyz(door_x + nx * .15, door_y + ny * .15, 1.56), 22.0)
                break
    return result


def scene_setup():
    scene = bpy.context.scene
    scene.unit_settings.system = 'METRIC'
    scene.render.engine = 'CYCLES'
    scene.cycles.samples = 16
    scene.cycles.use_denoising = True
    scene.render.resolution_x = 1440
    scene.render.resolution_y = 920
    scene.render.resolution_percentage = 100
    scene.render.image_settings.file_format = 'PNG'
    scene.view_settings.view_transform = 'AgX'
    world = bpy.data.worlds.new('Daylight')
    world.use_nodes = True
    background = world.node_tree.nodes['Background']
    background.inputs['Color'].default_value = (.55, .70, .92, 1)
    background.inputs['Strength'].default_value = .48
    scene.world = world
    bpy.ops.object.light_add(type='SUN')
    sun = bpy.context.object
    sun.data.energy = 2.0
    sun.data.angle = math.radians(7)
    bpy.ops.object.light_add(type='AREA')
    interior_fill = bpy.context.object
    interior_fill.data.energy = 42
    interior_fill.data.shape = 'DISK'
    interior_fill.data.size = 1.1
    bpy.ops.object.camera_add()
    scene.camera = bpy.context.object
    scene.camera.data.clip_start = .025
    scene.camera.data.clip_end = 120
    return scene, sun, interior_fill


def main():
    args = arguments()
    source = ROOT / args.placements
    data = json.loads(source.read_text(encoding='utf-8'))
    views = cameras(data)
    views = {name: views[name] for name in args.views if name in views}
    if not views:
        raise ValueError('No camera can be placed for requested views')
    bpy.ops.wm.read_factory_settings(use_empty=True)
    scene, sun, interior_fill = scene_setup()
    output = ROOT / args.output
    output.mkdir(parents=True, exist_ok=True)
    instances = []
    crop_radius = 52
    for placement in data['placements']:
        if any(distance(target.x, -target.y, placement) < crop_radius
               for _, target, _ in views.values()):
            instances.append(placement)
    groups = defaultdict(list)
    for p in instances:
        groups[p['model']].append(p)
    exact = data.get('derivedMeshes', {})
    templates = load_kit(set(groups) - set(exact))
    light_kit_materials()
    materials = {}
    for name in groups:
        if name in exact:
            templates[name] = exact_mesh(name, exact[name], materials)

    omitted = Counter()
    for name, group in groups.items():
        if name not in templates:
            if name.startswith('ggbot-'):
                omitted[name] = len(group)
                continue
            raise ValueError(f'Placement mesh {name} is absent from the source archive '
                             'and exact derivedMeshes export')
        for row in group:
            scale = row['scale']
            position = xyz(row['x'], row['y'], row.get('heightOffset', 0))
            transform = (Matrix.Translation(position) @
                         Matrix.Rotation(-row['heading'], 4, 'Z') @
                         Matrix.Scale(scale, 4))
            for mesh, basis in templates[name]:
                obj = bpy.data.objects.new(name, mesh)
                scene.collection.objects.link(obj)
                obj.matrix_world = transform @ basis
    print(f'Placement export: {source}. Showing {len(instances)} placements, '
          f'excluding optional GGBot cars {dict(omitted)}.', flush=True)
    for name, (position, target, field) in views.items():
        camera = scene.camera
        camera.location = position
        camera.rotation_euler = (target - position).to_track_quat('-Z', 'Y').to_euler()
        # Illuminate the façade and let skylight reach the entrance in both close views.
        toward_view = position - target
        toward_view.z = 0
        if name == 'interior':
            toward_view.negate()
        sunlight = toward_view.normalized().lerp(Vector((-.9, .4, 0)), .3)
        sunlight.z = .65 if name == 'interior' else 1.2
        sun.rotation_euler = (-sunlight).to_track_quat('-Z', 'Y').to_euler()
        interior_fill.hide_render = name != 'interior'
        if name == 'interior':
            interior_fill.location = position + Vector((0, 0, .65))
            interior_fill.rotation_euler = (target - interior_fill.location).to_track_quat(
                '-Z', 'Y').to_euler()
        camera.data.type = 'ORTHO' if name == 'district' else 'PERSP'
        if name == 'district':
            camera.data.ortho_scale = field
        else:
            camera.data.lens = field
        path = output / f'{name}.png'
        scene.render.filepath = str(path)
        bpy.ops.render.render(write_still=True)
        print(f'CITY_RUNTIME_STUDY {name} at '
              f'({target.x:.2f}, {-target.y:.2f}, {target.z:.2f}): {path}', flush=True)


if __name__ == '__main__':
    main()
