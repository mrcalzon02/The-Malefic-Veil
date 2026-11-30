"""Inspect the actual staged city kit GLBs and prove the paired-section example.

blender -b --python-exit-code 1 --python tools/inspect_city_section_kit.py
"""
import hashlib
import json
import math
import struct
import sys
from pathlib import Path

import bpy
from mathutils import Matrix, Vector
from mathutils.bvhtree import BVHTree

sys.path.insert(0, str(Path(__file__).resolve().parent))
from build_city_section_kit import BASE, FACES, PRE, ROOT, save
from inspect_structure_quality import inspect
from structure_art import render_export, reset


def binary_geometry(objects, relaxed_glazing=False):
    points, polygons = [], []
    for obj in objects:
        if relaxed_glazing and obj.get('is_window_glazing'):
            continue
        first = len(points)
        points.extend(obj.matrix_world @ v.co for v in obj.data.vertices)
        polygons.extend(tuple(first + i for i in p.vertices) for p in obj.data.polygons)
    return BVHTree.FromPolygons(points, polygons)


def across(axis, sign, face, offset, height):
    origin = [offset, offset, height]
    origin[axis] = face + sign * .52
    direction = [0, 0, 0]
    direction[axis] = -sign
    return origin, direction


def target_hit(tree, axis, sign, face, offset, height):
    origin, direction = across(axis, sign, face, offset, height)
    return tree.ray_cast(Vector(origin), Vector(direction), 1.04)[0] is not None


def gltf_json(path):
    payload = path.read_bytes()
    length, chunk_type = struct.unpack_from('<II', payload, 12)
    if payload[:4] != b'glTF' or chunk_type != 0x4E4F534A:
        raise ValueError(f'Invalid GLB JSON chunk in {path.name}')
    return json.loads(payload[20:20 + length])


def validate(record, path, objects):
    bounds = [[min((o.matrix_world @ v.co)[i] for o in objects for v in o.data.vertices)
               for i in range(3)], [max((o.matrix_world @ v.co)[i] for o in objects
                                       for v in o.data.vertices) for i in range(3)]]
    tree = binary_geometry(objects, relaxed_glazing=True)
    failures = []

    def need(predicate, message):
        if not predicate:
            failures.append(message)

    mode = record['assembly_mode']
    if mode in ('volumetric-section', 'covered-section'):
        need(all(abs(bounds[j][i] - record['local_bounds_z_up'][j][i]) < .002
                 for j in range(2) for i in range(3)), 'Native cube envelope changed')

    if mode == 'volumetric-section':
        for face, (axis, sign) in FACES.items():
            opened = face in record['open_faces']
            axis_pos = sign * 1.5
            for height in (.30, 1.5, 2.67):
                for offset in (-1.25, 0, 1.25):
                    opening = record.get('aperture', {})
                    through = opened
                    if opening.get('face') == face:
                        x0, x1, z0, z1 = opening['rect_xz']
                        through |= x0 < offset < x1 and z0 < height < z1
                    intersects = target_hit(tree, axis, sign, axis_pos, offset, height)
                    need(intersects != through, f'{face} x={offset} z={height} clearance mismatch')
        for direction, expected_z in ((-1, .12), (1, 2.88)):
            result = tree.ray_cast(Vector((0, 0, 1.5)), Vector((0, 0, direction)), 2)[0]
            need(result is not None and abs(result.z - expected_z) < .002,
                 f'Incorrect floor or ceiling at Z={expected_z}')
    elif mode == 'covered-section':
        for face, (axis, sign) in FACES.items():
            clear = not target_hit(tree, axis, sign, sign * 1.5, 0, 1.5)
            need(clear, f'{face} covered side unexpectedly blocked')
        result = tree.ray_cast(Vector((0, 0, 1.5)), Vector((0, 0, 1)), 2)[0]
        need(result is not None and result.z > 2.3, 'Missing or low overhead cover')
    elif mode == 'flat-shell':
        need(bounds[1][1] - bounds[0][1] < .55, 'Flat component became a volume')
        aperture = record.get('source_aperture_bounds')
        if aperture:
            lo, hi = aperture
            for fraction in (.20, .50, .80):
                z = lo[2] + (hi[2] - lo[2]) * fraction
                for x_factor in (.2, .5, .8):
                    x = lo[0] + (hi[0] - lo[0]) * x_factor
                    need(not target_hit(tree, 1, 1, 0, x, z),
                         f'Flat recess blocked at x={x:.2f}, z={z:.2f}')
        else:
            need(target_hit(tree, 1, 1, 0, 0, 1.5), 'Blank flat fails its wall clearance check')
    elif mode == 'interior-infill':
        need(all(abs(bounds[j][i] - record['local_bounds_z_up'][j][i]) < .002
                 for j in range(2) for i in range(3)), 'Interior infill envelope changed')
        if record.get('opening') == 'interior-door':
            for height in (.24, 1.2, 2.15):
                for x in (-.45, 0, .45):
                    need(not target_hit(tree, 1, 1, 0, x, height),
                         f'Interior door passage blocked at x={x}, z={height}')

    root = gltf_json(path)
    if record['has_separate_transparent_glazing']:
        panes = [node for node in root['nodes'] if node.get('extras', {}).get('is_window_glazing')]
        blend = len(panes) == 1 and all(
            root['materials'][primitive['material']].get('alphaMode') == 'BLEND'
            for primitive in root['meshes'][panes[0]['mesh']]['primitives']
        )
        need(blend, 'Removable window node lacks exported BLEND alpha')
    need(all('bufferView' in image for image in root.get('images', [])),
         'GLB unexpectedly uses external image sidecars')
    return dict(id=record['id'], sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
                bounds_z_up=bounds, assembly_mode=mode, failures=failures)


def add_part(record, offset, angle):
    before = set(bpy.context.scene.objects)
    bpy.ops.import_scene.gltf(filepath=str(ROOT / record['path']))
    objects = set(bpy.context.scene.objects) - before
    transform = Matrix.Translation(Vector(offset)) @ Matrix.Rotation(angle, 4, 'Z')
    for obj in objects:
        if obj.parent is None:
            obj.matrix_world = transform @ obj.matrix_world
    bpy.context.view_layer.update()
    return [obj for obj in objects if obj.type == 'MESH']


def connected_example(parts):
    reset()
    layout = [
        ('city-section-a-entry', (-1.5, 0, 0), 0),
        ('city-section-a-corner', (-1.5, -3, 0), math.pi / 2),
        ('city-section-a-window', (1.5, -3, 0), -math.pi / 2),
        ('city-section-b-covered', (-1.5, 3, 0), 0),
    ]
    meshes = [obj for ident, location, angle in layout
              for obj in add_part(parts[ident], location, angle)]
    tree = binary_geometry(meshes, relaxed_glazing=True)
    failures = []
    for label, axis, side, boundary, offset, width, continuous_floor in (
        ('entrance-room seam', 1, 1, -1.5, -1.5, 2.76, True),
        ('corner-window seam', 0, 1, 0, -3, 2.76, True),
        ('porch entry', 1, 1, 1.5, -1.5, 1.05, False),
    ):
        for height in (.25, 1.05, 1.95):
            for side_offset in (-.36 * width, 0, .36 * width):
                if target_hit(tree, axis, side, boundary, offset + side_offset, height):
                    failures.append(f'{label} obstructed at offset={side_offset}, height={height}')
        if continuous_floor:
            for distance in (-.15, -.01, .01, .15):
                origin = [offset, offset, .6]
                origin[axis] = boundary + distance
                hit = tree.ray_cast(Vector(origin), Vector((0, 0, -1)), .9)[0]
                if hit is None or abs(hit.z - .12) > .002:
                    failures.append(f'{label} floor discontinuity at distance={distance}')

    ident = 'city-section-connected-example'
    out = BASE / ident
    out.mkdir(parents=True, exist_ok=True)
    path = out / (ident + '.glb')
    bpy.context.preferences.filepaths.save_version = 0
    bpy.ops.file.pack_all()
    bpy.ops.wm.save_as_mainfile(filepath=str(out / (ident + '.blend')))
    bpy.ops.export_scene.gltf(filepath=str(path), export_format='GLB',
                              export_extras=True, export_animations=False)
    record = dict(id=ident, path=path.relative_to(ROOT).as_posix(), category='structure',
                  faction='shared', plot_id='plot-10', organic=False,
                  continuous_surfaces=[], assembly_mode='connected-example',
                  layout=[dict(part=asset, position=position, turn_degrees=round(math.degrees(rotation)))
                          for asset, position, rotation in layout])
    save(out / 'authored-contract.json', record)
    render_export(path, PRE / ident, front_positive_y=True)
    make_cutaway(path, out, ident)
    return record, failures


def make_cutaway(path, out, ident):
    import bmesh

    # The demonstration scene is loaded from its export. Only the derived
    # review view drops the upper faces, leaving the full runtime mesh intact.
    reset()
    bpy.ops.import_scene.gltf(filepath=str(path))
    bpy.context.view_layer.update()
    for obj in [obj for obj in bpy.context.scene.objects if obj.type == 'MESH']:
        bm = bmesh.new()
        bm.from_mesh(obj.data)
        if obj.get('module_role') == 'covered-section':
            bm.free()
            continue
        plane_point = obj.matrix_world.inverted() @ Vector((0, 0, 1.28))
        plane_normal = obj.matrix_world.to_3x3().transposed() @ Vector((0, 0, 1))
        bmesh.ops.bisect_plane(bm, geom=[*bm.verts, *bm.edges, *bm.faces], dist=.000001,
                               plane_co=plane_point, plane_no=plane_normal, clear_outer=True)
        bm.to_mesh(obj.data)
        bm.free()
    cutaway = out / 'review-cutaway.glb'
    bpy.ops.export_scene.gltf(filepath=str(cutaway), export_format='GLB',
                              export_extras=True, export_animations=False)
    temporary = out / 'cutaway-renders'
    render_export(cutaway, temporary, front_positive_y=True, resolution=(960, 820))
    # Keep evidence for the full export; add the derived cutaway's own digest
    # and exact origin separately so it cannot count as a full-export view.
    output = PRE / ident / 'cutaway.png'
    output.write_bytes((temporary / 'front.png').read_bytes())
    save(out / 'derived-view.json', dict(source_sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
         cutaway_glb_sha256=hashlib.sha256(cutaway.read_bytes()).hexdigest(),
         render_path=output.relative_to(ROOT).as_posix(),
         render_sha256=hashlib.sha256(output.read_bytes()).hexdigest()))


def main():
    parts = json.loads((ROOT / 'data/city-section-contracts.json').read_text(encoding='utf-8'))
    reports = []
    inspection = []
    for record in parts.values():
        inspection.append(inspect({key: record[key] for key in ('id', 'path', 'category')}))
        objects = [obj for obj in bpy.context.scene.objects if obj.type == 'MESH']
        bpy.context.view_layer.update()
        reports.append(validate(record, ROOT / record['path'], objects))
    example, example_failures = connected_example(parts)
    inspection.append(inspect({key: example[key] for key in ('id', 'path', 'category')}))
    parts[example['id']] = example
    reports.append(dict(id=example['id'], failures=example_failures))
    existing = json.loads((ROOT / 'reports/faction-structures-refined-inspection.json')
                          .read_text(encoding='utf-8'))
    references = [row for row in existing if row['category'].startswith('reference-')]
    save('reports/city-section-inspection.json', references + inspection)
    save('reports/city-section-clearance.json', reports)
    save('build/city-section-validation-contracts.json', parts)
    failures = {report['id']: report['failures'] for report in reports if report['failures']}
    print(json.dumps(dict(tested=len(reports), failures=failures), indent=2), flush=True)
    return int(bool(failures))


if __name__ == '__main__':
    if main():
        sys.exit(2)
