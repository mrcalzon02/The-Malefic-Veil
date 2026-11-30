"""Verify authored city fit and portals from the reimported GLBs."""
import hashlib
import json
import sys
from pathlib import Path

import bpy
from mathutils import Vector

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tools'))
from build_city_associated_kit import FLOOR_TOP, ROOF_BOTTOM, ROLES, THEMES, save
from inspect_city_section_kit import binary_geometry, gltf_json, target_hit
from inspect_structure_quality import inspect


def measure(record):
    path = ROOT / record['path']
    inspected = inspect({key: record[key] for key in ('id', 'path', 'category')})
    bpy.context.view_layer.update()
    meshes = [obj for obj in bpy.context.scene.objects if obj.type == 'MESH']
    positions = [obj.matrix_world @ vertex.co for obj in meshes for vertex in obj.data.vertices]
    bounds = [[op(point[i] for point in positions) for i in range(3)] for op in (min, max)]
    tree = binary_geometry(meshes, relaxed_glazing=True)
    failures = []

    def require(condition, description):
        if not condition:
            failures.append(description)

    require(all(abs(bounds[side][axis] - record['local_bounds_z_up'][side][axis]) < .002
                for side in range(2) for axis in range(3)), 'Cell bounds do not match the contract')

    role = record['role']
    if role in {'floor', 'roof'}:
        send = -1 if role == 'floor' else 1
        start = 1.5
        expected_z = FLOOR_TOP if role == 'floor' else ROOF_BOTTOM
        for x in (-1.43, 0, 1.43):
            for y in (-1.43, 0, 1.43):
                target = tree.ray_cast(Vector((x, y, start)), Vector((0, 0, send)), 2)[0]
                require(target is not None and abs(target.z - expected_z) < .002,
                        f'{role} is missing the continuous seam plane at ({x}, {y})')
    else:
        half_width = bounds[1][0]
        for x in (-.85 * half_width, .85 * half_width):
            for z in (.23, 1.04, 2.78):
                require(target_hit(tree, 1, 1, 0, x, z),
                        f'Expected enclosed wall shoulder at X={x:.3f}, Z={z:.3f}')
        if opening := record['opening']:
            width = opening['width']
            low = opening['bottom']
            high = opening['top']
            for x in (-.457 * width, 0, .457 * width):
                for share in (.04, .5, .96):
                    z = low + share * (high - low)
                    require(not target_hit(tree, 1, 1, 0, x, z),
                            f'Opening blocked at X={x:.3f}, Z={z:.3f}')
        else:
            for z in (.23, 1.5, 2.78):
                require(target_hit(tree, 1, 1, 0, 0, z), f'Solid wall leaks through at Z={z:.3f}')

    actual_anchors = {obj.get('snap_id'): obj for obj in bpy.context.scene.objects
                      if obj.get('is_snap_anchor')}
    require(set(actual_anchors) == {anchor['id'] for anchor in record['anchors']},
            'Exported snap anchor IDs differ from the catalogue')
    for anchor in record['anchors']:
        obj = actual_anchors.get(anchor['id'])
        if obj is None:
            continue
        name = anchor['id']
        m = obj.matrix_world
        require((m.translation - Vector(anchor['position'])).length < .002,
                f'{name} position does not match the catalogue')
        require(((m.to_3x3() @ Vector((0, 0, 1))) - Vector(anchor['normal'])).length < .002,
                f'{name} snap face normal does not match the catalogue')
        require(((m.to_3x3() @ Vector((1, 0, 0))) - Vector(anchor['tangent'])).length < .002,
                f'{name} snap tangent does not match the catalogue')
        require(obj.get('snap_family') == anchor['family'], f'{name} snap family mismatch')

    file = gltf_json(path)
    require(all('bufferView' in image for image in file.get('images', [])),
            'Missing embedded surface images')
    panes = [node for node in file['nodes'] if node.get('extras', {}).get('is_window_glazing')]
    if role == 'wall-window':
        alpha = len(panes) == 1 and all(file['materials'][primitive['material']].get('alphaMode') == 'BLEND'
                                 for primitive in file['meshes'][panes[0]['mesh']]['primitives'])
        require(alpha, 'Missing distinct BLEND pane')
    else:
        require(not panes, 'Non-window has a glazing object')

    return inspected, dict(
        id=record['id'], sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
        measured_bounds_z_up=bounds, verified_anchor_count=len(actual_anchors), failures=failures
    )


def main():
    contracts = json.loads((ROOT / 'data/city-associated-contracts.json').read_text(encoding='utf-8'))
    existing = json.loads((ROOT / 'reports/faction-structures-refined-inspection.json')
                          .read_text(encoding='utf-8'))
    references = [row for row in existing if row['category'].startswith('reference-')]
    updates, reports = [], []
    for record in contracts.values():
        inspection, report = measure(record)
        updates.append(inspection)
        reports.append(report)
        print('ASSOCIATED_INSPECTED', record['id'], report['failures'], flush=True)
    for role in ROLES:
        matches = [record for record in contracts.values() if record['role'] == role]
        if len(matches) != len(THEMES) or not all(row['anchors'] == matches[0]['anchors'] for row in matches):
            reports.append(dict(id=role + '-interoperability',
                                failures=['Matching role anchors differ across themes']))
    save('reports/city-associated-inspection.json', references + updates)
    save('reports/city-associated-fit.json', reports)
    failures = {row['id']: row['failures'] for row in reports if row['failures']}
    print(json.dumps(dict(tested=len(updates), failures=failures)), flush=True)
    return int(bool(failures))


if __name__ == '__main__':
    if main():
        sys.exit(2)
