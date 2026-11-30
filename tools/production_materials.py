"""Original procedural construction surfaces, baked albedo + roughness atlases.

Uses world-scale detail and anatomical material zones; no source photo reuse.
"""
import sys,math,json,hashlib,tempfile
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parent))
from structure_art import *

PALETTES={
 'paint':((.025,.10,.105),(.20,.37,.32),.72),
 'oxide':((.035,.022,.014),(.43,.16,.035),.94),
 'steel':((.035,.045,.05),(.36,.39,.36),.42),
 'wood':((.025,.017,.008),(.34,.20,.075),.90),
 'redwood':((.025,.013,.009),(.31,.062,.025),.90),
 'stone':((.055,.065,.054),(.31,.29,.22),.95),
 'iron':((.009,.013,.012),(.10,.13,.115),.62),
 'blight':((.008,.012,.006),(.13,.17,.045),.80),
 'ceramic':((.05,.018,.011),(.40,.17,.065),.70),
 'shell':((.002,.008,.012),(.025,.065,.055),.44),
 'membrane':((.015,.002,.006),(.16,.018,.038),.24),
 'tendon':((.035,.023,.008),(.26,.17,.05),.62),
 'vascular':((.018,.007,.012),(.14,.025,.04),.31),
 'mineral':((.006,.016,.006),(.065,.09,.015),.78),
 'canvas':((.025,.032,.012),(.16,.18,.07),.97),
 'linen':((.07,.052,.025),(.39,.34,.20),.96),
 'hide':((.03,.015,.012),(.22,.10,.045),.83),
}

def shader(kind,grain_axis=2):
    lo,hi,rough=PALETTES[kind];m=bpy.data.materials.new('V2_'+kind);m.use_nodes=True;n=m.node_tree.nodes;l=m.node_tree.links;p=n.get('Principled BSDF')
    c=n.new('ShaderNodeTexCoord');scale=n.new('ShaderNodeVectorMath');scale.operation='MULTIPLY';grain=[16,16,16];grain[grain_axis]=.45;scale.inputs[1].default_value=grain if 'wood' in kind else (1,1,1);l.new(c.outputs['Object'],scale.inputs[0])
    a=n.new('ShaderNodeTexNoise');a.inputs['Scale'].default_value=5 if kind not in ('shell','tendon') else 11;a.inputs['Detail'].default_value=4;a.inputs['Roughness'].default_value=.72;l.new(scale.outputs[0],a.inputs[0])
    b=n.new('ShaderNodeTexNoise');b.inputs['Scale'].default_value=85 if kind in ('steel','oxide','paint','iron') else 48;b.inputs['Detail'].default_value=3;l.new(scale.outputs[0],b.inputs[0])
    mix=n.new('ShaderNodeMath');mix.operation='MULTIPLY_ADD';mix.inputs[1].default_value=.72;mix.inputs[2].default_value=0;l.new(a.outputs['Fac'],mix.inputs[0])
    fine=n.new('ShaderNodeMath');fine.operation='MULTIPLY';fine.inputs[1].default_value=.28;l.new(b.outputs['Fac'],fine.inputs[0]);add=n.new('ShaderNodeMath');add.operation='ADD';l.new(mix.outputs[0],add.inputs[0]);l.new(fine.outputs[0],add.inputs[1])
    ramp=n.new('ShaderNodeValToRGB');ramp.color_ramp.elements[0].position=.22;ramp.color_ramp.elements[0].color=(*lo,1);ramp.color_ramp.elements[1].position=.78;ramp.color_ramp.elements[1].color=(*hi,1);l.new(add.outputs[0],ramp.inputs[0])
    if kind=='paint':
        chips=n.new('ShaderNodeMixRGB');chips.blend_type='MIX';l.new(ramp.outputs[0],chips.inputs[1]);chips.inputs[2].default_value=(.26,.075,.018,1)
        mask=n.new('ShaderNodeMath');mask.operation='GREATER_THAN';mask.inputs[1].default_value=.59;l.new(a.outputs['Fac'],mask.inputs[0]);l.new(mask.outputs[0],chips.inputs[0]);l.new(chips.outputs[0],p.inputs['Base Color'])
    else:l.new(ramp.outputs[0],p.inputs['Base Color'])
    p.inputs['Roughness'].default_value=rough
    rr=n.new('ShaderNodeMapRange');rr.inputs['To Min'].default_value=max(.1,rough-.16);rr.inputs['To Max'].default_value=min(1,rough+.12);l.new(b.outputs['Fac'],rr.inputs['Value']);l.new(rr.outputs[0],p.inputs['Roughness'])
    bump=n.new('ShaderNodeBump');bump.inputs['Strength'].default_value=.25;bump.inputs['Distance'].default_value=.007;l.new(b.outputs['Fac'],bump.inputs['Height']);l.new(bump.outputs[0],p.inputs['Normal'])
    if kind in ('steel','iron'):p.inputs['Metallic'].default_value=.68
    return m

def materials():
    result={k:shader(k) for k in PALETTES}
    for k in ('wood','redwood'):
        for axis in range(3):result[k+'-'+str(axis)]=shader(k,axis)
    return result

def organic_shader(role=''):
    m=shader('shell');m.name='V2 anatomical blended shell / membrane / tendon';n=m.node_tree.nodes;l=m.node_tree.links;p=n.get('Principled BSDF')
    coord=n.new('ShaderNodeTexCoord');sep=n.new('ShaderNodeSeparateXYZ');l.new(coord.outputs['Generated'],sep.inputs[0]);x,y,z=[sep.outputs[i] for i in range(3)]
    def op(kind,a,b):
        q=n.new('ShaderNodeMath');q.operation=kind
        for i,v in enumerate((a,b)):
            if isinstance(v,(int,float)):q.inputs[i].default_value=v
            else:l.new(v,q.inputs[i])
        return q.outputs[0]
    def smooth(value,a,b,reverse=False):
        q=n.new('ShaderNodeMapRange');q.interpolation_type='SMOOTHERSTEP';q.clamp=True;q.inputs['From Min'].default_value=a;q.inputs['From Max'].default_value=b;q.inputs['To Min'].default_value=1 if reverse else 0;q.inputs['To Max'].default_value=0 if reverse else 1;l.new(value,q.inputs['Value']);return q.outputs[0]
    def add_layer(kind,mask):
        color=p.inputs['Base Color'].links[0].from_socket;rough=p.inputs['Roughness'].links[0].from_socket
        lo,hi,r=PALETTES[kind];noise=n.new('ShaderNodeTexNoise');noise.inputs['Scale'].default_value=42;noise.inputs['Detail'].default_value=3;l.new(coord.outputs['Object'],noise.inputs[0]);ramp=n.new('ShaderNodeValToRGB');ramp.color_ramp.elements[0].color=(*lo,1);ramp.color_ramp.elements[1].color=(*hi,1);l.new(noise.outputs['Fac'],ramp.inputs[0])
        mix=n.new('ShaderNodeMixRGB');l.new(mask,mix.inputs[0]);l.new(color,mix.inputs[1]);l.new(ramp.outputs[0],mix.inputs[2]);l.new(mix.outputs[0],p.inputs['Base Color'])
        rm=n.new('ShaderNodeMixRGB');l.new(mask,rm.inputs[0]);l.new(rough,rm.inputs[1]);rm.inputs[2].default_value=(r,r,r,1);l.new(rm.outputs[0],p.inputs['Roughness'])
    ellipse=op('ADD',op('POWER',op('DIVIDE',op('SUBTRACT',x,.5),.31),2),op('POWER',op('DIVIDE',op('SUBTRACT',z,.55),.37),2))
    structural=role.startswith(('floor','roof','foundation'))
    if not structural:add_layer('membrane',op('MULTIPLY',smooth(ellipse,.65,1.1,True),smooth(y,.18,.40,True)))
    sides=op('MINIMUM',op('ABSOLUTE',op('SUBTRACT',x,.15),0),op('ABSOLUTE',op('SUBTRACT',x,.85),0))
    weather=n.new('ShaderNodeTexNoise');weather.inputs['Scale'].default_value=5;weather.inputs['Detail'].default_value=3;l.new(coord.outputs['Generated'],weather.inputs[0]);jitter=op('MULTIPLY',op('SUBTRACT',weather.outputs['Fac'],.5),.12)
    add_layer('tendon',op('MULTIPLY',smooth(op('ADD',sides,jitter),.02,.065,True),smooth(z,.12,.25)))
    add_layer('mineral',smooth(z,.08,.19,True))
    return m

def classify(name,faction,index=0):
    name=name.lower()
    if any(t in name for t in ('hide','tattered','shelter')):return 'hide'
    if any(t in name for t in ('linen','straw','effigy','bolster')):return 'linen'
    if any(t in name for t in ('canvas','canopy','fabric','sewn','bedroll','sleeping','ground sheet','tension','guy rope','binding twine')):return 'canvas'
    if faction=='unraveled':
        if any(t in name for t in ('concrete','stone','footing')):return 'stone'
        if any(t in name for t in ('pipe','bolt','fixing','gear','shaft','hoop','nosing','channel','strut','pot','chain','strap','tap','handle','hinge','lantern','underframe','handrail','guard rail','window bar')):return 'steel'
        if any(t in name for t in ('sheet','panel','folded','salvage')):return ('paint','oxide','steel')[index%3]
        return 'wood'
    if faction=='penitent':
        if any(t in name for t in ('blight','thorn','root','malefic')):return 'blight'
        if any(t in name for t in ('stone','masonry','mortar','footing','ash')):return 'stone'
        if any(t in name for t in ('iron','chain','hook','gear','blade','cauldron','hoop')):return 'iron'
        if any(t in name for t in ('pot','jar','cistern')):return 'ceramic'
        return 'redwood' if index%3==0 else 'wood'
    return 'shell'

def zone_object(o,faction,mats,index=0):
    o.data.materials.clear()
    if faction!='begotten' or not o.name.startswith('Living_Surface'):
        key=classify(o.name,faction,index)
        if 'wood' in key:key+='-'+str(max(range(3),key=lambda i:o.dimensions[i]))
        o.data.materials.append(mats[key]);return
    o.data.materials.append(organic_shader(o.get('material_role','')));return

def group_hardware(objects):
    hard=[o for o in objects if not o.name.startswith(('Living_Surface','Blight_Surface'))]
    if len(hard)<2:return objects
    bpy.ops.object.select_all(action='DESELECT')
    names=[o.name for o in hard]
    for o in hard:o.select_set(True)
    bpy.context.view_layer.objects.active=hard[0];bpy.ops.object.join();o=bpy.context.object;o.name='Intentional_hardware_assembly';o['intentional_piece_names']=json.dumps(names)
    return [o]+[p for p in objects if p not in hard]

def atlas_export(ident,out,anchors,resolution=2048,bake_normal=False):
    """Individually unwrap groups into explicit area-weighted nonoverlapping cells."""
    out.mkdir(parents=True,exist_ok=True);tempfile.tempdir=str(out.resolve());objects=[o for o in bpy.context.scene.objects if o.type=='MESH'];objects=group_hardware(objects)
    weighted=[]
    for o in objects:
        bpy.ops.object.select_all(action='DESELECT');o.select_set(True);bpy.context.view_layer.objects.active=o
        bpy.ops.object.mode_set(mode='EDIT');bpy.ops.mesh.select_all(action='SELECT');bpy.ops.uv.smart_project(angle_limit=1.12,island_margin=.018);bpy.ops.object.mode_set(mode='OBJECT')
        area=sum(p.area for p in o.data.polygons);weighted.append((o,max(area,.02)))
    cells={}
    def split(items,rect):
        if len(items)==1:cells[items[0][0]]=rect;return
        total=sum(w for _,w in items);left=[];weight=0
        for item in items[:-1]:
            left.append(item);weight+=item[1]
            if weight>=total/2:break
        right=items[len(left):];x,y,w,h=rect
        if w>=h:cut=w*weight/total;split(left,(x,y,cut,h));split(right,(x+cut,y,w-cut,h))
        else:cut=h*weight/total;split(left,(x,y,w,cut));split(right,(x,y+cut,w,h-cut))
    split(sorted(weighted,key=lambda v:-v[1]),(0,0,1,1));pad=4/resolution
    for o,(x,y,w,h) in cells.items():
        cell=[x+pad,y+pad,x+w-pad,y+h-pad];assert min(w,h)>pad*3
        uv=o.data.uv_layers.active.data
        for loop in uv:loop.uv=(cell[0]+loop.uv.x*(cell[2]-cell[0]),cell[1]+loop.uv.y*(cell[3]-cell[1]))
        o['atlas_uv_cell']=cell
    mats={m for o in objects for m in o.data.materials};images={}
    bpy.context.scene.render.bake.margin=2;bpy.context.scene.render.bake.use_clear=True
    bake_maps=[('albedo','DIFFUSE'),('roughness','ROUGHNESS')]
    if bake_normal:bake_maps.append(('normal','NORMAL'))
    for kind,baketype in bake_maps:
        img=bpy.data.images.new(ident+'-'+kind,resolution,resolution);images[kind]=img
        if kind in ('roughness','normal'):img.colorspace_settings.name='Non-Color'
        for m in mats:
            node=m.node_tree.nodes.new('ShaderNodeTexImage');node.image=img;m.node_tree.nodes.active=node
        bpy.ops.object.select_all(action='DESELECT')
        for o in objects:o.select_set(True)
        bpy.context.view_layer.objects.active=objects[0];bpy.ops.object.bake(type=baketype)
        img.filepath_raw=str(out/(ident+'-'+kind+'.png'));img.file_format='PNG';img.save();img.pack()
    material=bpy.data.materials.new(ident+' PBR atlas');material.use_nodes=True;p=material.node_tree.nodes.get('Principled BSDF')
    for kind,socket in [('albedo','Base Color'),('roughness','Roughness')]:
        n=material.node_tree.nodes.new('ShaderNodeTexImage');n.image=images[kind];material.node_tree.links.new(n.outputs['Color'],p.inputs[socket])
    if bake_normal:
        normal=material.node_tree.nodes.new('ShaderNodeTexImage');normal.image=images['normal']
        mapping=material.node_tree.nodes.new('ShaderNodeNormalMap')
        material.node_tree.links.new(normal.outputs['Color'],mapping.inputs['Color'])
        material.node_tree.links.new(mapping.outputs['Normal'],p.inputs['Normal'])
    for o in objects:
        o.data.materials.clear();o.data.materials.append(material)
        for p in o.data.polygons:p.material_index=0
    root=bpy.data.objects.new(ident+'__ROOT',None);bpy.context.collection.objects.link(root)
    for o in objects:o.parent=root
    for a in anchors:
        o=bpy.data.objects.new('SNAP__'+a['id'],None);bpy.context.collection.objects.link(o);o.parent=root;o.location=a['position'];normal=Vector(a['normal']);t=Vector(a.get('tangent',[1,0,0]));o.rotation_euler=Matrix((t,normal.cross(t),normal)).transposed().to_euler();o['is_snap_anchor']=True;o['snap_id']=a['id'];o['snap_family']=a['family'];o['normal_z_up']=list(normal);o['tangent_z_up']=list(t)
    bpy.ops.object.select_all(action='SELECT');path=out/(ident+'.glb');bpy.ops.export_scene.gltf(filepath=str(path),export_format='GLB',use_selection=True,export_extras=True,export_animations=False)
    bpy.ops.file.pack_all();bpy.ops.wm.save_as_mainfile(filepath=str(out/(ident+'-source.blend')))
    return path,objects,sum(w for _,w in weighted)
