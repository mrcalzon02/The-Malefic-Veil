"""Build original civic and workshop modules for the existing 3 m city cell."""
import json
import sys
from pathlib import Path

import bpy
from mathutils import Vector

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tools'))
from build_city_section_kit import FACES, cut, glazing, port, remove_degenerate_faces, save
from production_materials import atlas_export
from structure_art import box, render_export, reset

BASE = ROOT / 'build/candidates/city-associated-kit'
PREVIEWS = ROOT / 'previews/city-sections/associated-kit'
THEMES = ('civic-brick', 'workshop-steel')
ROLES = ('floor', 'wall', 'wall-door', 'wall-window', 'roof', 'partition', 'wall-return')
FLOOR_TOP = .12
ROOF_BOTTOM = 2.88
THICKNESS = .18
OPENINGS = {
    'wall-door': {'width': 1.05, 'bottom': FLOOR_TOP, 'top': 2.22},
    'wall-window': {'width': 1.50, 'bottom': .95, 'top': 2.15},
    'partition': {'width': .92, 'bottom': FLOOR_TOP, 'top': 2.18},
}


def cardinal_positions(z):
    for name, (axis, sign) in FACES.items():
        point = [0, 0, z]
        outward = [0, 0, 0]
        tangent = [0, 0, 0]
        point[axis] = sign * 1.5
        outward[axis] = sign
        tangent[1 - axis] = 1
        yield name, point, outward, tangent


def snap_frames(role, half_width):
    if role in ('floor', 'roof'):
        base_height = FLOOR_TOP if role == 'floor' else ROOF_BOTTOM
        seat_type = 'city-wall-seat' if role == 'floor' else 'city-wall-cap'
        vertical = 1 if role == 'floor' else -1
        anchors = [port('cell-origin', (0, 0, 0), (0, 0, 1), 'city-cell-origin')]
        for name, point, outward, along in cardinal_positions(base_height):
            anchors.append(port(name, point, outward, 'city-' + role + '-edge', (0, 0, 1)))
            anchors.append(port(name + '-wall', point, (0, 0, vertical), seat_type, along))
        return anchors
    if role == 'partition':
        return [
            port('cell-origin', (0, 0, 0), (0, 0, 1), 'city-cell-origin'),
            port('door-threshold', (0, 0, FLOOR_TOP), (0, 1, 0), 'city-interior-door', (0, 0, 1)),
        ]
    anchors = [
        port('left', (-half_width, 0, 1.5), (-1, 0, 0), 'city-flat-edge', (0, 0, 1)),
        port('right', (half_width, 0, 1.5), (1, 0, 0), 'city-flat-edge', (0, 0, 1)),
        port('floor-seat', (0, 0, FLOOR_TOP), (0, 0, -1), 'city-wall-seat'),
        port('roof-cap', (0, 0, ROOF_BOTTOM), (0, 0, 1), 'city-wall-cap'),
    ]
    if role == 'wall-door':
        anchors.append(port('door-threshold', (0, 0, FLOOR_TOP), (0, 1, 0),
                            'city-flat-threshold', (0, 0, 1)))
    return anchors


def contract(theme, role):
    width = 3 - 2 * THICKNESS if role in {'partition', 'wall-return'} else 3
    limits = [[-width / 2, -THICKNESS, FLOOR_TOP], [width / 2, 0, ROOF_BOTTOM]]
    if role == 'floor':
        limits = [[-1.5, -1.5, 0], [1.5, 1.5, FLOOR_TOP]]
    elif role == 'roof':
        limits = [[-1.5, -1.5, ROOF_BOTTOM], [1.5, 1.5, 3]]
    elif role == 'partition':
        limits[0][1], limits[1][1] = -.07, .07
    ident = f'city-associated-{theme}-{role}'
    return dict(id=ident, theme=theme, role=role, category='snap-component',
                placement_kind='snap-component', plot_id='plot-5', faction='shared',
                organic=False, continuous_surfaces=[], local_bounds_z_up=limits,
                opening=OPENINGS.get(role), cell_size_m=3,
                anchors=snap_frames(role, width / 2),
                path=f'build/candidates/city-associated-kit/{ident}/{ident}.glb')


class Surface:
    """Small material graph builders using metre-scale coordinates at bake time."""
    def __init__(self, name, roughness):
        self.material = bpy.data.materials.new(name)
        self.material.use_nodes = True
        self.nodes = self.material.node_tree.nodes
        self.links = self.material.node_tree.links
        self.shader = self.nodes.get('Principled BSDF')
        geometry = self.nodes.new('ShaderNodeNewGeometry')
        self.position = geometry.outputs['Position']
        separate = self.nodes.new('ShaderNodeSeparateXYZ')
        self.links.new(self.position, separate.inputs[0])
        self.x, self.y, self.z = separate.outputs
        self.shader.inputs['Roughness'].default_value = roughness

    def in_socket(self, socket, value):
        if isinstance(value, bpy.types.NodeSocket):
            self.links.new(value, socket)
        else:
            socket.default_value = value

    def math(self, operation, a, b=0):
        node = self.nodes.new('ShaderNodeMath')
        node.operation = operation
        self.in_socket(node.inputs[0], a)
        self.in_socket(node.inputs[1], b)
        return node.outputs[0]

    def vector(self, x, y, z):
        node = self.nodes.new('ShaderNodeCombineXYZ')
        for input_, value in zip(node.inputs, (x, y, z)):
            self.in_socket(input_, value)
        return node.outputs[0]

    def mix(self, weight, a, b):
        node = self.nodes.new('ShaderNodeMixRGB')
        for input_, value in zip(node.inputs, (weight, a, b)):
            self.in_socket(input_, value)
        return node.outputs[0]

    def grain(self, scale, low, high):
        tex = self.nodes.new('ShaderNodeTexNoise')
        self.links.new(self.position, tex.inputs['Vector'])
        tex.inputs['Scale'].default_value = scale
        tex.inputs['Detail'].default_value = 2.6
        return self.mix(tex.outputs['Fac'], (*low, 1), (*high, 1))

    def masonry(self, vector, width, height, gap, first, second, mortar, offset=.5):
        brick = self.nodes.new('ShaderNodeTexBrick')
        self.links.new(vector, brick.inputs['Vector'])
        brick.offset = offset
        for key, value in {
            'Scale': 1, 'Brick Width': width, 'Row Height': height,
            'Mortar Size': gap, 'Mortar Smooth': .003,
            'Color1': (*first, 1), 'Color2': (*second, 1), 'Mortar': (*mortar, 1),
        }.items():
            brick.inputs[key].default_value = value
        return brick.outputs['Color']

    def rim(self, width):
        extents = self.math('MAXIMUM', self.math('ABSOLUTE', self.x), self.math('ABSOLUTE', self.y))
        return self.math('GREATER_THAN', extents, 1.5 - width)

    def finish(self, color):
        self.links.new(color, self.shader.inputs['Base Color'])
        return self.material


def floor_surface(civic):
    surface = Surface('Cut stone lobby floor' if civic else 'Workshop sealed concrete', .84)
    if civic:
        tile = surface.masonry(surface.position, .50, .50, .012, (.23, .22, .18),
                               (.42, .36, .27), (.13, .12, .10), offset=0)
        edge = surface.grain(27, (.11, .11, .092), (.20, .18, .14))
        return surface.finish(surface.mix(surface.rim(.115), tile, edge))
    concrete = surface.grain(18, (.12, .135, .123), (.31, .32, .28))
    paint = surface.grain(26, (.30, .25, .12), (.48, .38, .17))
    edge_line = surface.math('MULTIPLY', surface.rim(.22), surface.math('SUBTRACT', 1, surface.rim(.18)))
    return surface.finish(surface.mix(edge_line, concrete, paint))


def roof_surface(civic):
    surface = Surface('Civic bitumen roof and coping' if civic else 'Oxidised standing seam roof', .85)
    if civic:
        deck = surface.masonry(surface.position, .75, .50, .007, (.10, .095, .08),
                               (.185, .17, .145), (.072, .069, .06), offset=0)
        flashing = surface.grain(24, (.25, .22, .17), (.37, .33, .26))
        return surface.finish(surface.mix(surface.rim(.13), deck, flashing))
    steel = surface.grain(14, (.13, .16, .155), (.25, .30, .26))
    ridge = surface.grain(22, (.24, .25, .20), (.36, .37, .30))
    highlighted = surface.math('GREATER_THAN', surface.z, 2.979)
    return surface.finish(surface.mix(highlighted, steel, ridge))


def wall_surface(civic, role):
    surface = Surface('Brick with plaster lining' if civic else 'Workshop painted steel and lining', .88)
    if civic:
        color = surface.masonry(surface.vector(surface.x, surface.z, surface.y), .35, .13,
                                .010, (.23, .091, .050), (.40, .185, .10), (.25, .22, .17))
        plinth = surface.grain(19, (.18, .16, .12), (.34, .30, .23))
        plaster = surface.grain(15, (.40, .36, .29), (.57, .51, .41))
    else:
        color = surface.grain(18, (.085, .15, .13), (.18, .26, .20))
        plinth = surface.grain(24, (.135, .15, .139), (.25, .25, .22))
        plaster = surface.grain(18, (.25, .28, .26), (.42, .45, .42))
    low = surface.math('LESS_THAN', surface.z, .39)
    facade = surface.mix(low, color, plinth)
    skirting = surface.math('LESS_THAN', surface.z, .25)
    lining = surface.mix(skirting, plaster, plinth)
    if role == 'partition':
        return surface.finish(lining)
    exterior = surface.math('GREATER_THAN', surface.y, -.04)
    return surface.finish(surface.mix(exterior, lining, facade))


def rib_profile(half_width, base, peak, spacing):
    """Biased breakpoints describe continuous raised sheet-metal seams."""
    profile = [(-half_width, base)]
    center = -half_width + spacing * .5
    while center < half_width - .055:
        profile.extend(((center - .034, base), (center - .013, peak),
                        (center + .013, peak), (center + .034, base)))
        center += spacing
    return [*profile, (half_width, base)]


def extrude(name, profile, axis, low, high, material):
    """Extrude a closed cross-section with deliberate seam geometry."""
    if axis == 'Y':
        vertices = [(x, at, other) for at in (low, high) for x, other in profile]
    else:
        vertices = [(x, other, at) for at in (low, high) for x, other in profile]
    count = len(profile)
    faces = [tuple(reversed(range(count))), tuple(range(count, 2 * count))]
    for i in range(count):
        j = (i + 1) % count
        faces.append((i, j, count + j, count + i))
    mesh = bpy.data.meshes.new(name)
    mesh.from_pydata(vertices, [], faces)
    mesh.update()
    obj = bpy.data.objects.new(name, mesh)
    bpy.context.collection.objects.link(obj)
    mesh.materials.append(material)
    import bmesh

    bm = bmesh.new()
    bm.from_mesh(mesh)
    bmesh.ops.recalc_face_normals(bm, faces=list(bm.faces))
    bm.to_mesh(mesh)
    bm.free()
    return obj


def model(record):
    theme, role = record['theme'], record['role']
    civic = theme == 'civic-brick'
    lo, hi = record['local_bounds_z_up']
    dimensions = tuple(b - a for a, b in zip(lo, hi))
    center = tuple((a + b) / 2 for a, b in zip(lo, hi))
    if role == 'floor':
        return box('Floor slab', center, dimensions, floor_surface(civic), bevel=.004)
    if role == 'roof':
        surface = roof_surface(civic)
        if civic:
            return box('Civic roof slab', center, dimensions, surface, bevel=.004)
        lower = [(-1.5, ROOF_BOTTOM), (1.5, ROOF_BOTTOM)]
        upper = rib_profile(1.5, 2.958, 3.0, .50)
        return extrude('Standing seam roof', lower + list(reversed(upper)), 'Y', -1.5, 1.5, surface)

    surface = wall_surface(civic, role)
    if civic or role == 'partition':
        obj = box('Wall enclosure', center, dimensions, surface, bevel=0)
    else:
        half_width = dimensions[0] * .5
        back = [(-half_width, -THICKNESS), (half_width, -THICKNESS)]
        outer = rib_profile(half_width, -.027, 0, .32)
        obj = extrude('Continuous profiled steel wall', back + list(reversed(outer)),
                      'Z', FLOOR_TOP, ROOF_BOTTOM, surface)
    if opening := record['opening']:
        bottom = opening['bottom']
        if abs(bottom - FLOOR_TOP) < .0001:
            bottom -= .22
        top = opening['top']
        cut(obj, (0, 0, (bottom + top) / 2),
            (opening['width'], .65, top - bottom), surface)
    return obj


def add_removable_pane(record, root):
    aperture = record['opening']
    half_width = aperture['width'] / 2 + .005
    z0, z1 = aperture['bottom'] - .005, aperture['top'] + .005
    y = -.095
    mesh = glazing(record['id'] + ' glass',
                   [(-half_width, y, z0), (half_width, y, z0),
                    (half_width, y, z1), (-half_width, y, z1)], [(0, 1, 2, 3)])
    pane = bpy.data.objects.new('REMOVABLE_GLASS', mesh)
    pane['is_window_glazing'] = True
    bpy.context.collection.objects.link(pane)
    pane.parent = root


def build(record, resolution):
    reset()
    opaque = model(record)
    remove_degenerate_faces(opaque)
    opaque['city_theme'] = record['theme']
    opaque['city_module_role'] = record['role']
    output = BASE / record['id']
    output.mkdir(parents=True, exist_ok=True)
    bpy.context.preferences.filepaths.save_version = 0
    bpy.ops.wm.save_as_mainfile(filepath=str(output / (record['id'] + '-editable.blend')))
    path, _, _ = atlas_export(record['id'], output, record['anchors'], resolution)
    if record['role'] == 'wall-window':
        root = next(obj for obj in bpy.context.scene.objects if obj.name.endswith('__ROOT'))
        add_removable_pane(record, root)
        bpy.ops.object.select_all(action='SELECT')
        bpy.ops.export_scene.gltf(filepath=str(path), export_format='GLB', export_extras=True,
                                  export_animations=False)
        bpy.ops.file.pack_all()
        bpy.ops.wm.save_as_mainfile(filepath=str(output / (record['id'] + '-source.blend')))
    save(output / 'authored-contract.json', record)
    render_export(path, PREVIEWS / record['id'], front_positive_y=True, resolution=(704, 616))
    print('ASSOCIATED_BUILT', record['id'], flush=True)


def main():
    args = sys.argv[sys.argv.index('--') + 1:] if '--' in sys.argv else []
    resolution = 1024
    catalogue = [contract(theme, role) for theme in THEMES for role in ROLES]
    identifiers = {part['id'] for part in catalogue}
    if unknown := set(args) - identifiers:
        raise ValueError('Unknown city part IDs: ' + ', '.join(sorted(unknown)))
    for record in catalogue:
        if not args or record['id'] in args:
            build(record, resolution)
    records = {part['id']: part for part in catalogue if (ROOT / part['path']).is_file()}
    save('data/city-associated-contracts.json', records)


if __name__ == '__main__':
    main()
