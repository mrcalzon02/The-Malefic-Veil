"""Independent fit checks for exported ground and facade street assets."""
import hashlib
import json
import sys
from pathlib import Path

import bpy
from mathutils import Vector

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tools'))
from inspect_city_section_kit import binary_geometry
from structure_art import reset

STAGE = ROOT / 'build/candidates/city-street-kit'
REPORT = ROOT / 'reports/city-street-fit.json'


def review(record):
    reset()
    path = ROOT / record['path']
    bpy.ops.import_scene.gltf(filepath=str(path))
    bpy.context.view_layer.update()
    objects = [obj for obj in bpy.context.scene.objects if obj.type == 'MESH']
    tree = binary_geometry(objects)
    vertices = [obj.matrix_world @ v.co for obj in objects for v in obj.data.vertices]
    minimum = [min(v[i] for v in vertices) for i in range(3)]
    maximum = [max(v[i] for v in vertices) for i in range(3)]
    problems = []

    def expect(condition, problem):
        if not condition:
            problems.append(problem)

    anchor_axis = 2 if record['mount'] == 'floor' else 1
    nearest_mount = minimum[anchor_axis]
    mount_allowance = .002 if anchor_axis == 2 else .008
    expect(abs(nearest_mount) <= mount_allowance,
           f'Construction surface contact is {nearest_mount:.4f} m from anchor plane')

    def cast(origin, direction, depth):
        return tree.ray_cast(Vector(origin), Vector(direction), depth)[0]

    measured = {}
    role = record['role']
    if role == 'fuel-canopy':
        clearances = []
        for x in (-.70, 0, .70):
            for y in (-.70, 0, .70):
                ceiling = cast((x, y, 1.8), (0, 0, 1), 1.4)
                expect(ceiling is not None, f'Canopy is open to sky at ({x},{y})')
                if ceiling is not None:
                    clearances.append(ceiling.z)
                    expect(ceiling.z >= 2.45, f'Vehicle clearance below 2.45 m at ({x},{y})')
            clear_vehicle = cast((x, -1.7, 1.9), (0, 1, 0), 3.4)
            expect(clear_vehicle is None, f'Canopy blocks vehicle through-lane at X={x}')
        for x in (-1.31, 1.31):
            for y in (-1.31, 1.31):
                support = cast((x+.21, y, 2.42), (-1, 0, 0), .44)
                expect(support is not None, f'Missing upper column at ({x},{y})')
        if clearances:
            measured['minimum_ceiling_height_m'] = min(clearances)
    elif role == 'striped-awning':
        for x in (-.8, 0, .8):
            upper = cast((x, .52, .1), (0, 0, 1), .48)
            expect(upper is not None, f'Canvas has no cover at X={x}')
        measured['wall_projection_m'] = maximum[1]
    elif role == 'fuel-pump':
        face = cast((0, .5, 1.35), (0, -1, 0), .45)
        expect(face is not None and face.y > .216, 'Pump display does not project from housing')
        for label, point in (('hose outlet', (.302, -.07, .92)), ('nozzle junction', (.340, .106, 1.01))):
            hit = tree.find_nearest(Vector(point), .035)[0]
            expect(hit is not None, f'Fuel pump {label} missing from expected location')
    elif role == 'diner-sign':
        for x in (-1, 0, 1):
            base = cast((x, -.06, .25), (0, 1, 0), .12)
            expect(base is not None and abs(base.y) < .008, f'Sign mount misses facade at X={x}')
    return dict(id=record['id'], sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
                measured_bounds_z_up=[minimum, maximum], measurements=measured, failures=problems)


def main():
    contracts = [json.loads(path.read_text(encoding='utf-8'))
                 for path in sorted(STAGE.glob('*/authored-contract.json'))]
    if not contracts:
        raise ValueError('No staged city street contracts')
    requested = sys.argv[sys.argv.index('--') + 1:] if '--' in sys.argv else []
    if requested:
        contracts = [record for record in contracts if record['role'] in requested]
    results = [review(record) for record in contracts]
    print(json.dumps(results, indent=2))
    if not requested:
        REPORT.write_text(json.dumps(results, indent=2) + '\n', encoding='utf-8')
    return int(any(result['failures'] for result in results))


if __name__ == '__main__':
    sys.exit(main())
