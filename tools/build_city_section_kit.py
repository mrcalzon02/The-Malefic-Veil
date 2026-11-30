"""Volumetric city sections plus actual Kenney B-flat and open-section pieces.

The building cubes stay whole volumes. Source UVs and uniform scale are retained.
Only explicit interfaces/doors/windows are opened; open source sections stay open.
"""
import sys,json,hashlib,zipfile
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tools'))
import bpy,bmesh
from structure_art import reset, box, render_export
from production_materials import atlas_export
SOURCE=ROOT/'build/candidates/city-interiors-calibration';BASE=ROOT/'build/candidates/city-sections';PRE=ROOT/'previews/city-sections'
SCALE=3.;THICKNESS=.12
FACES={'north':(1,1),'south':(1,-1),'east':(0,1),'west':(0,-1)}
def port(ident, position, normal, family, tangent=(1, 0, 0)):
    """Construct a shared city attachment frame in local Blender axes."""
    return dict(id=ident, position=position, normal=normal, family=family, tangent=tangent)


def save(path,value):
    path=ROOT/path;path.parent.mkdir(parents=True,exist_ok=True);path.write_text(json.dumps(value,indent=2)+'\n',encoding='utf-8')
def catalog():
    rows=[('a-entry','wall-a',['south'],'door'),('a-window','wall-a',['south'],'window'),('a-through','wall-a',['north','south'],None),('a-corner','wall-a',['south','east'],None),('b-corner','wall-b',['south','east'],None),('b-hall','wall-b',['north','south','east','west'],None),('a-covered','wall-a-open',[],None),('b-covered','wall-b-open',[],None),('b-flat','wall-b-flat',[],None),('b-flat-window','wall-b-flat-window',[],'source-window'),('b-flat-garage','wall-b-flat-garage',[],'source-garage')]
    result=[]
    for label,source,joins,opening in rows:
        flat='-flat' in source;ident='city-section-'+label
        result.append(dict(id=ident,source_model=source,source_to_metre=SCALE,source_scale_mode='UNIFORM_XYZ',assembly_mode='flat-shell' if flat else 'covered-section' if source.endswith('-open') else 'volumetric-section',open_faces=joins,opening=opening,category='snap-component',placement_kind='snap-component',plot_id='plot-5',faction='shared',organic=False,continuous_surfaces=[],isolated_atlas_cells=False,local_bounds_z_up=[[-1.5,-.5 if flat else -1.5,0],[1.5,.01 if flat else 1.5,3]],anchors=[port(face,([0,0,1.5][:axis]+[side*1.5]+[0,0,1.5][axis+1:]),([0,0,0][:axis]+[side]+[0,0,0][axis+1:]),'city-section-join',(0,0,1)) for face,(axis,side) in FACES.items()] if not flat else [port('left',(-1.5,0,1.5),(-1,0,0),'city-flat-edge',(0,0,1)),port('right',(1.5,0,1.5),(1,0,0),'city-flat-edge',(0,0,1))],path=f'build/candidates/city-sections/{ident}/{ident}.glb'))
    result.extend(infill_catalog())
    return result


def infill_catalog():
    """Three complementary components for assembling a shell from B flats."""
    entries = [
        ('floor', [[-1.5, -1.5, 0], [1.5, 1.5, .12]], None),
        ('roof', [[-1.5, -1.5, 2.88], [1.5, 1.5, 3]], None),
        ('partition-door', [[-1.38, -.06, .12], [1.38, .06, 2.88]], 'interior-door'),
    ]
    for name, bounds, opening in entries:
        ident = 'city-section-interior-' + name
        z = bounds[0][2]
        anchors = [port('cell-origin', (0, 0, 0), (0, 0, 1), 'city-cell-origin')]
        if opening is None:
            for face, (axis, sign) in FACES.items():
                point = [0, 0, z]
                normal = [0, 0, 0]
                point[axis] = sign * 1.5
                normal[axis] = sign
                anchors.append(port(face, point, normal, f'city-{name}-edge', (0, 0, 1)))
        else:
            anchors.append(port('door-threshold', (0, 0, .12), (0, 1, 0),
                                'city-interior-door', (0, 0, 1)))
        yield dict(id=ident, source_model=None, assembly_mode='interior-infill',
                   open_faces=[], opening=opening, category='snap-component',
                   placement_kind='snap-component', plot_id='plot-5', faction='shared',
                   organic=False, continuous_surfaces=[], isolated_atlas_cells=False,
                   local_bounds_z_up=bounds, anchors=anchors,
                   path=f'build/candidates/city-sections/{ident}/{ident}.glb')


def author_infill(record, plaster, floor):
    lo, hi = record['local_bounds_z_up']
    if record['opening'] == 'interior-door':
        partition = box('Interior partition with doorway', (0, 0, 1.5),
                        (2.76, .12, 2.76), plaster, bevel=0)
        cut(partition, (0, 0, 1.02), (1.05, .40, 2.40), plaster)
        return
    dimensions = tuple(b - a for a, b in zip(lo, hi))
    center = tuple((a + b) / 2 for a, b in zip(lo, hi))
    box('Slab', center, dimensions, floor, bevel=.003)


def finish(kind):
    m=bpy.data.materials.new('Interior '+kind);m.use_nodes=True;n=m.node_tree.nodes;l=m.node_tree.links;p=n.get('Principled BSDF');base=(.40,.39,.34) if kind=='plaster' else (.25,.25,.23)
    c=n.new('ShaderNodeTexCoord');noise=n.new('ShaderNodeTexNoise');noise.inputs['Scale'].default_value=24;noise.inputs['Detail'].default_value=2;l.new(c.outputs['Object'],noise.inputs[0])
    ramp=n.new('ShaderNodeValToRGB');ramp.color_ramp.elements[0].color=(*(x*.85 for x in base),1);ramp.color_ramp.elements[1].color=(*(x*1.08 for x in base),1);l.new(noise.outputs['Fac'],ramp.inputs[0]);l.new(ramp.outputs['Color'],p.inputs['Base Color']);p.inputs['Roughness'].default_value=.9;return m
def extract_source(models):
    """Use the committed CC0 ZIP, including the external image sidecars."""
    prefix = 'Models/GLB format/'
    archive = ROOT / 'assets/game/kenney/retro-urban-kit-2.0.zip'
    SOURCE.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(archive) as pack:
        texture_entries = [entry for entry in pack.namelist()
                           if entry.startswith(prefix + 'Textures/') and entry.endswith('.png')]
        for entry in texture_entries + [f'{prefix}{name}.glb' for name in sorted(models)]:
            target = SOURCE / entry.removeprefix(prefix)
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(pack.read(entry))


def enable_diffuse_bake(material):
    """Preserve Kenney's unlit texture and UVs while baking as diffuse colour."""
    nodes = material.node_tree.nodes
    links = material.node_tree.links
    texture = next((node for node in nodes if node.type == 'TEX_IMAGE'), None)
    if texture is None or texture.image is None or not texture.image.size[0]:
        raise RuntimeError(f'Missing source texture for {material.name}')
    texture.interpolation = 'Closest'
    uv = nodes.new('ShaderNodeUVMap')
    uv.uv_map = 'SOURCE_UV'
    links.new(uv.outputs[0], texture.inputs['Vector'])
    bsdf = nodes.get('Principled BSDF') or nodes.new('ShaderNodeBsdfPrincipled')
    output = next(node for node in nodes if node.type == 'OUTPUT_MATERIAL')
    links.new(texture.outputs['Color'], bsdf.inputs['Base Color'])
    links.new(bsdf.outputs[0], output.inputs['Surface'])
    bsdf.inputs['Metallic'].default_value = 0.0
    bsdf.inputs['Roughness'].default_value = 0.85


def import_source(name):
    bpy.ops.import_scene.gltf(filepath=str(SOURCE / (name + '.glb')), merge_vertices=True)
    bpy.context.view_layer.update()
    objects = [obj for obj in bpy.context.scene.objects if obj.type == 'MESH']
    materials = set()
    for obj in objects:
        world = obj.matrix_world.copy()
        obj.parent = None
        obj.matrix_world = world
        obj.scale *= SCALE
        bpy.ops.object.select_all(action='DESELECT')
        obj.select_set(True)
        bpy.context.view_layer.objects.active = obj
        bpy.ops.object.transform_apply(location=True, rotation=True, scale=True)
        shell = bmesh.new()
        shell.from_mesh(obj.data)
        bmesh.ops.remove_doubles(shell, verts=list(shell.verts), dist=0.00001)
        if name in ('wall-a', 'wall-b'):
            bmesh.ops.recalc_face_normals(shell, faces=list(shell.faces))
        shell.to_mesh(obj.data)
        shell.free()
        obj.data.uv_layers.active.name = 'SOURCE_UV'
        materials.update(obj.data.materials)
    for material in materials:
        enable_diffuse_bake(material)
    for obj in list(bpy.context.scene.objects):
        if obj.type != 'MESH':
            bpy.data.objects.remove(obj, do_unlink=True)
    return objects


def cut(o,center,size,material):
    cutter=box('Opening cutter',center,size,material,bevel=0);bpy.context.view_layer.objects.active=o
    mod=o.modifiers.new('Actual opening','BOOLEAN');mod.operation='DIFFERENCE';mod.solver='EXACT';mod.object=cutter
    if hasattr(mod,'material_mode'):mod.material_mode='TRANSFER'
    bpy.ops.object.modifier_apply(modifier=mod.name);bpy.data.objects.remove(cutter,do_unlink=True)
def glazing(name,points,faces):
    me=bpy.data.meshes.new(name);me.from_pydata(points,[],faces);me.update()
    uv=me.uv_layers.new(name='Glass UV')
    for p in me.polygons:
        for i,loop in enumerate(p.loop_indices):uv.data[loop].uv=((0,0),(1,0),(1,1),(0,1))[i%4]
    m=bpy.data.materials.new('Transparent removable glazing');m.use_nodes=True;p=m.node_tree.nodes.get('Principled BSDF');p.inputs['Roughness'].default_value=.12;p.inputs['Alpha'].default_value=.18
    if 'Transmission Weight' in p.inputs:p.inputs['Transmission Weight'].default_value=.35
    if hasattr(m,'surface_render_method'):m.surface_render_method='BLENDED'
    image=bpy.data.images.new(name+' tint',128,128,alpha=True);image.generated_color=(.16,.25,.28,1);image.pack()
    n=m.node_tree.nodes.new('ShaderNodeTexImage');n.image=image;m.node_tree.links.new(n.outputs['Color'],p.inputs['Base Color']);me.materials.append(m)
    return me
def remove_degenerate_faces(obj):
    """Remove numerical zero-area faces before UV baking.

    Leave real cut boundaries (including optional glazing) untouched.
    """
    mesh = bmesh.new()
    mesh.from_mesh(obj.data)
    bmesh.ops.remove_doubles(mesh, verts=list(mesh.verts), dist=.000005)
    bmesh.ops.dissolve_degenerate(mesh, edges=list(mesh.edges), dist=.000001)
    bmesh.ops.triangulate(mesh, faces=list(mesh.faces), quad_method='BEAUTY', ngon_method='BEAUTY')
    invalid = [face for face in mesh.faces if face.calc_area() <= 1e-10]
    bmesh.ops.delete(mesh, geom=invalid, context='FACES_ONLY')
    loose = [vertex for vertex in mesh.verts if not vertex.link_faces]
    bmesh.ops.delete(mesh, geom=loose, context='VERTS')
    mesh.to_mesh(obj.data)
    mesh.free()
    obj.data.update()


def build(s):
    reset()
    source_model = s['source_model']
    objects = import_source(source_model) if source_model else []
    plaster, floor = finish('plaster'), finish('floor')
    glass = []
    slot = None
    if s['assembly_mode'] == 'interior-infill':
        author_infill(s, plaster, floor)
    covered=s['assembly_mode']=='covered-section';flat=s['assembly_mode']=='flat-shell'
    if flat:
        for o in objects:
            bm=bmesh.new();bm.from_mesh(o.data);remove=[]
            for face in bm.faces:
                name=o.data.materials[face.material_index].name.lower()
                if name.startswith(('windows','wall_garage')):
                    pts=[tuple(v.co) for v in face.verts]
                    if slot is None:slot=[]
                    slot.extend(pts);remove.append(face)
            bmesh.ops.delete(bm,geom=remove,context='FACES');bm.to_mesh(o.data);bm.free()
    if not covered:
        for o in objects:
            original_count=len(o.data.materials)
            for _ in range(original_count):o.data.materials.append(plaster)
            bpy.context.view_layer.objects.active=o;mod=o.modifiers.new('Interior wall thickness','SOLIDIFY');mod.thickness=THICKNESS;mod.offset=-1;mod.use_even_offset=True;mod.material_offset=original_count;mod.material_offset_rim=original_count;bpy.ops.object.modifier_apply(modifier=mod.name)
            for face in s['open_faces']:
                axis,side=FACES[face];center=[0,0,1.5];center[axis]=side*1.5;size=[2.76,2.76,2.76];size[axis]=.6;cut(o,center,size,plaster)
            if s['opening'] in ('door','window'):
                rect=[-.525,.525,.12,2.22] if s['opening']=='door' else [-.60,.60,.94,2.14]
                x0,x1,z0,z1=rect;cut(o,((x0+x1)/2,1.5,(z0+z1)/2),(x1-x0,.6,z1-z0),plaster);s['aperture']=dict(face='north',rect_xz=rect)
                if s['opening']=='window':glass.append(glazing(s['id']+' glass',[(x0-.01,1.44,z0-.01),(x1+.01,1.44,z0-.01),(x1+.01,1.44,z1+.01),(x0-.01,1.44,z1+.01)],[(0,1,2,3)]))
    if slot:
        lo=[min(p[i] for p in slot) for i in range(3)];hi=[max(p[i] for p in slot) for i in range(3)];s['source_aperture_bounds']= [lo,hi]
        if s['opening']=='source-window':glass.append(glazing(s['id']+' glass',[(lo[0],lo[1],lo[2]),(hi[0],lo[1],lo[2]),(hi[0],lo[1],hi[2]),(lo[0],lo[1],hi[2])],[(0,1,2,3)]))
    meshes=[o for o in bpy.context.scene.objects if o.type=='MESH']
    for o in meshes:
        remove_degenerate_faces(o)
        o['source_model']=source_model or 'authored';o['module_role']=s['assembly_mode']
        # Preserve SOURCE_UV while unwrapping/baking into a different UV layer.
        atlas=o.data.uv_layers.new(name='BakedAtlas');o.data.uv_layers.active=atlas;atlas.active_render=True
    out=BASE/s['id']
    out.mkdir(parents=True, exist_ok=True)
    bpy.context.preferences.filepaths.save_version = 0
    bpy.ops.file.pack_all()
    bpy.ops.wm.save_as_mainfile(filepath=str(out / (s['id'] + '-editable.blend')))
    path,meshes,area=atlas_export(s['id'],out,s['anchors'],2048)
    for o in meshes:
        for name in [layer.name for layer in o.data.uv_layers if layer.name!='BakedAtlas']:
            layer=o.data.uv_layers.get(name)
            if layer is not None:o.data.uv_layers.remove(layer)
    # Keep glazing separate from opaque shell baking; alpha must survive GLB.
    root=next(o for o in bpy.context.scene.objects if o.name.endswith('__ROOT'))
    for me in glass:
        o=bpy.data.objects.new('REMOVABLE_GLASS',me);bpy.context.collection.objects.link(o);o.parent=root;o['is_window_glazing']=True
    bpy.ops.object.select_all(action='SELECT');bpy.ops.export_scene.gltf(filepath=str(path),export_format='GLB',export_extras=True,export_animations=False)
    bpy.ops.file.pack_all();bpy.ops.wm.save_as_mainfile(filepath=str(out/(s['id']+'-source.blend')))
    if source_model:
        s['source_sha256'] = hashlib.sha256((SOURCE / (source_model + '.glb')).read_bytes()).hexdigest()
    s['wall_thickness_m']=THICKNESS;s['clear_interior_m']=[2.76,2.76,2.76] if not flat and not covered else None;s['has_separate_transparent_glazing']=bool(glass);s['intentional_separate_meshes']=[o.name for o in bpy.context.scene.objects if o.type=='MESH'];save(out/'authored-contract.json',s)
    render_export(path,PRE/s['id'],front_positive_y=True);print('SECTION_BUILT',s['id'],flush=True)
if __name__=='__main__':
    args=sys.argv[sys.argv.index('--')+1:] if '--' in sys.argv else []
    selected = [part for part in catalog() if not args or part['id'] in args]
    if args and set(args) != {part['id'] for part in selected}:
        raise ValueError('Unknown city section IDs: ' + ', '.join(sorted(set(args) - {p['id'] for p in selected})))
    extract_source({part['source_model'] for part in selected if part['source_model']})
    for part in selected:
        build(part)
    contract_paths = [BASE / part['id'] / 'authored-contract.json' for part in catalog()]
    parts = [json.loads(path.read_text(encoding='utf-8'))
             for path in contract_paths if path.is_file()]
    save('data/city-section-kit.json',dict(schema_version=1,module_grid_m=3,construction_modes=['volumetric-section','covered-section','flat-shell','interior-infill'],parts=parts));save('data/city-section-contracts.json',{s['id']:s for s in parts})
