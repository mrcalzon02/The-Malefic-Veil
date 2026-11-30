"""Shared original structure authoring, baked material and export-review helpers."""
import bpy
import bmesh
import math
import json
import hashlib
import tempfile
from pathlib import Path
from mathutils import Vector,Matrix
from mathutils.noise import noise_vector
from bpy_extras.object_utils import world_to_camera_view
from finish_structure_candidate import cleanup

ROOT=Path(__file__).resolve().parents[1]
SOURCE=ROOT/'assets/textures/structures/material-source-v1.png'

def material(name,panel,scale=1,color=(1,1,1),projection='BOX',face=None):
    m=bpy.data.materials.new(name);m.use_nodes=True
    n=m.node_tree.nodes;l=m.node_tree.links;p=n.get('Principled BSDF')
    p.inputs['Roughness'].default_value=.88
    coord=n.new('ShaderNodeTexCoord')
    tex=n.new('ShaderNodeTexImage');tex.image=bpy.data.images.load(str(SOURCE),check_existing=True)
    # Use a source panel via UV remapping. For triplanar material sampling, a
    # shader group computes three projected samples and blends by surface normal.
    sep=n.new('ShaderNodeSeparateXYZ');l.new(coord.outputs['Object'],sep.inputs[0])
    normal=n.new('ShaderNodeNewGeometry');ns=n.new('ShaderNodeSeparateXYZ');l.new(normal.outputs['Normal'],ns.inputs[0])
    def mathnode(op,a,b):
        o=n.new('ShaderNodeMath');o.operation=op
        if isinstance(a,(int,float)):o.inputs[0].default_value=a
        else:l.new(a,o.inputs[0])
        if isinstance(b,(int,float)):o.inputs[1].default_value=b
        else:l.new(b,o.inputs[1])
        return o.outputs[0]
    def sample(u,v):
        u=mathnode('MULTIPLY',u,scale);v=mathnode('MULTIPLY',v,scale)
        if face:
            u=mathnode('ADD',u,face[0]);v=mathnode('ADD',v,face[1])
        else:
            u=mathnode('FRACT',u,0);v=mathnode('FRACT',v,0)
        # Guard against bleeding into an adjacent source panel.
        u=mathnode('ADD',mathnode('MULTIPLY',u,.326),panel[0]/3+.003)
        v=mathnode('ADD',mathnode('MULTIPLY',v,.49),panel[1]/2+.005)
        vec=n.new('ShaderNodeCombineXYZ');l.new(u,vec.inputs[0]);l.new(v,vec.inputs[1])
        image=n.new('ShaderNodeTexImage');image.image=tex.image;image.extension='EXTEND'
        l.new(vec.outputs[0],image.inputs[0]);return image.outputs['Color']
    if face:
        base=sample(sep.outputs['X'],sep.outputs['Z'])
    else:
        samples=[sample(sep.outputs['Y'],sep.outputs['Z']),sample(sep.outputs['X'],sep.outputs['Z']),sample(sep.outputs['X'],sep.outputs['Y'])]
        weights=[mathnode('POWER',mathnode('ABSOLUTE',ns.outputs[i],0),4) for i in range(3)]
        total=mathnode('ADD',mathnode('ADD',weights[0],weights[1]),weights[2])
        accum=None
        for c,w in zip(samples,weights):
            mul=n.new('ShaderNodeVectorMath');mul.operation='SCALE';l.new(c,mul.inputs[0]);l.new(mathnode('DIVIDE',w,total),mul.inputs['Scale'])
            if accum is None:accum=mul.outputs[0]
            else:
                add=n.new('ShaderNodeVectorMath');add.operation='ADD';l.new(accum,add.inputs[0]);l.new(mul.outputs[0],add.inputs[1]);accum=add.outputs[0]
        base=accum
    tint=n.new('ShaderNodeVectorMath');tint.operation='MULTIPLY';tint.inputs[1].default_value=color
    l.new(base,tint.inputs[0]);l.new(tint.outputs[0],p.inputs['Base Color'])
    return m

def reset():
    bpy.ops.wm.read_factory_settings(use_empty=True)
    scene=bpy.context.scene;scene.unit_settings.system='METRIC'
    scene.render.engine='CYCLES';scene.cycles.samples=1
    scene.render.bake.use_pass_direct=False;scene.render.bake.use_pass_indirect=False;scene.render.bake.use_pass_color=True;scene.render.bake.margin=10
    return scene

def box(name,loc,dims,mat,rot=(0,0,0),bevel=.025):
    bpy.ops.mesh.primitive_cube_add(size=1,location=loc,rotation=rot)
    o=bpy.context.object;o.name=name;o.scale=dims
    bpy.ops.object.transform_apply(location=False,rotation=False,scale=True)
    o.data.materials.append(mat)
    if bevel:
        m=o.modifiers.new('Edge wear bevel','BEVEL');m.width=min(bevel,min(dims)*.20);m.segments=2
        bpy.ops.object.modifier_apply(modifier=m.name)
    return o

def ellipsoid(name,loc,dims,mat=None):
    bpy.ops.mesh.primitive_uv_sphere_add(segments=24,ring_count=16,location=loc)
    o=bpy.context.object;o.name=name;o.scale=dims
    bpy.ops.object.transform_apply(location=False,rotation=False,scale=True)
    if mat:o.data.materials.append(mat)
    for p in o.data.polygons:p.use_smooth=True
    return o

def loft(name,points,radii,mat=None,sides=14,rough=0,ellipse=1):
    points=[Vector(p) for p in points];samples=[];rs=[]
    def cat(a,b,c,d,t):return .5*(2*b+(-a+c)*t+(2*a-5*b+4*c-d)*t*t+(-a+3*b-3*c+d)*t*t*t)
    for i in range(len(points)-1):
        for j in range(8):
            t=j/8
            samples.append(cat(points[max(0,i-1)],points[i],points[i+1],points[min(i+2,len(points)-1)],t))
            rs.append(max(.008,cat(radii[max(0,i-1)],radii[i],radii[i+1],radii[min(i+2,len(radii)-1)],t)))
    samples.append(points[-1]);rs.append(max(.008,radii[-1]))
    verts=[];faces=[];axis=Vector((1,0,0))
    for i,(p,r) in enumerate(zip(samples,rs)):
        tangent=(samples[min(i+1,len(samples)-1)]-samples[max(0,i-1)]).normalized()
        projected=axis-tangent*axis.dot(tangent)
        if projected.length<1e-5:
            reference=Vector((0,0,1)) if abs(tangent.z)<.9 else Vector((0,1,0))
            axis=tangent.cross(reference).normalized()
        else:axis=projected.normalized()
        other=tangent.cross(axis).normalized()
        for k in range(sides):
            a=k*math.tau/sides;q=axis*math.cos(a)+other*math.sin(a)*ellipse
            ripple=1+rough*noise_vector(p*6+q*2).x
            verts.append(p+q*r*ripple)
    for i in range(len(samples)-1):
        for k in range(sides):
            a=i*sides+k;b=i*sides+(k+1)%sides;faces.append((a,b,b+sides,a+sides))
    faces.extend([tuple(range(sides-1,-1,-1)),tuple((len(samples)-1)*sides+k for k in range(sides))])
    me=bpy.data.meshes.new(name);me.from_pydata(verts,[],faces);me.update()
    o=bpy.data.objects.new(name,me);bpy.context.scene.collection.objects.link(o)
    if mat:o.data.materials.append(mat)
    for p in me.polygons:p.use_smooth=True
    return o

def beam(name,a,b,r,mat,r2=None):return loft(name,[a,b],[r,r if r2 is None else r2],mat,sides=12)

def union(name,objects,mat,voxel=.025,budget=22000,smooth=4):
    bpy.ops.object.select_all(action='DESELECT')
    for o in objects:o.select_set(True)
    bpy.context.view_layer.objects.active=objects[0];bpy.ops.object.join();o=bpy.context.object;o.name=name
    m=o.modifiers.new('Continuous volume union','REMESH');m.mode='VOXEL';m.voxel_size=voxel;m.use_smooth_shade=True
    bpy.ops.object.modifier_apply(modifier=m.name)
    s=o.modifiers.new('Sculpted transitions','SMOOTH');s.factor=.8;s.iterations=smooth;bpy.ops.object.modifier_apply(modifier=s.name)
    cleanup(o)
    o.data.calc_loop_triangles()
    if len(o.data.loop_triangles)>budget:
        d=o.modifiers.new('Curvature preserving budget','DECIMATE');d.ratio=budget/len(o.data.loop_triangles);bpy.ops.object.modifier_apply(modifier=d.name)
    cleanup(o);o.data.materials.clear();o.data.materials.append(mat)
    for p in o.data.polygons:p.use_smooth=True
    return o

def cavity(body,loc,size):
    cut=ellipsoid('Temporary carved void',loc,size)
    for v in cut.data.vertices:v.co*=1+.10*noise_vector(v.co*8).x
    bpy.context.view_layer.objects.active=body
    m=body.modifiers.new('Carved physical cavity','BOOLEAN');m.operation='DIFFERENCE';m.object=cut
    bpy.ops.object.modifier_apply(modifier=m.name);bpy.data.objects.remove(cut,do_unlink=True);cleanup(body)

def bake_export(ident,out,texture_size=2048,ground_align=True,snap_anchors=None,uv_margin=.003,bake_margin=None,isolate_uv_objects=False):
    out.mkdir(parents=True,exist_ok=True);tempfile.tempdir=str(out)
    objects=[o for o in bpy.context.scene.objects if o.type=='MESH']
    bpy.ops.object.select_all(action='DESELECT')
    for o in objects:o.select_set(True)
    bpy.context.view_layer.objects.active=objects[0]
    bpy.ops.object.mode_set(mode='EDIT');bpy.ops.mesh.select_all(action='SELECT');bpy.ops.uv.smart_project(angle_limit=1.12,island_margin=uv_margin);bpy.ops.object.mode_set(mode='OBJECT')
    if bake_margin is not None:bpy.context.scene.render.bake.margin=bake_margin
    if isolate_uv_objects:
        # Some multi-object smart unwrap results overlap (notably tube caps).
        # Give separate physical pieces disjoint, padded atlas cells explicitly.
        grid=math.ceil(math.sqrt(len(objects)));pad=3/texture_size
        for index,o in enumerate(objects):
            x=index%grid/grid;y=index//grid/grid;size=1/grid
            cell=[x+pad,y+pad,x+size-pad,y+size-pad]
            for loop in o.data.uv_layers.active.data:
                loop.uv=(cell[0]+loop.uv.x*(cell[2]-cell[0]),cell[1]+loop.uv.y*(cell[3]-cell[1]))
            o['atlas_uv_cell']=cell
    atlas=bpy.data.images.new(ident+'-albedo',texture_size,texture_size)
    materials={m for o in objects for m in o.data.materials}
    for m in materials:
        n=m.node_tree.nodes.new('ShaderNodeTexImage');n.image=atlas;m.node_tree.nodes.active=n
    bpy.ops.object.bake(type='DIFFUSE')
    atlas.filepath_raw=str(out/(ident+'-albedo.png'));atlas.file_format='PNG';atlas.save();atlas.pack()
    mat=bpy.data.materials.new(ident+' shared atlas');mat.use_nodes=True
    n=mat.node_tree.nodes.new('ShaderNodeTexImage');n.image=atlas
    mat.node_tree.links.new(n.outputs['Color'],mat.node_tree.nodes['Principled BSDF'].inputs['Base Color'])
    mat.node_tree.nodes['Principled BSDF'].inputs['Roughness'].default_value=.88
    for o in objects:
        o.data.materials.clear();o.data.materials.append(mat)
        for p in o.data.polygons:p.material_index=0
    # Ground alignment is an explicit translation, never a change in scale.
    bpy.context.view_layer.update()
    ground_offset=-min((o.matrix_world@v.co).z for o in objects for v in o.data.vertices) if ground_align else 0
    for o in objects:o.location.z+=ground_offset
    root=bpy.data.objects.new(ident+'__ROOT',None);bpy.context.scene.collection.objects.link(root)
    root['ground_alignment_offset_m']=ground_offset
    for o in objects:o.parent=root
    for label,pos in [('placement',(0,0,0)),('interaction',(0,-1.5,1))]:
        s=bpy.data.objects.new(label+'_SOCKET',None);bpy.context.scene.collection.objects.link(s);s.parent=root;s.location=pos
    for anchor in snap_anchors or []:
        s=bpy.data.objects.new('SNAP__'+anchor['id'],None);bpy.context.scene.collection.objects.link(s);s.parent=root
        s.location=anchor['position'];s.empty_display_type='ARROWS';s.empty_display_size=.12
        normal=Vector(anchor['normal']).normalized();tangent=Vector(anchor.get('tangent',(1,0,0))).normalized()
        if abs(normal.dot(tangent))>.001:raise ValueError('Snap tangent must be perpendicular to its normal: '+anchor['id'])
        s.rotation_euler=Matrix((tangent,normal.cross(tangent),normal)).transposed().to_euler()
        s['snap_id']=anchor['id'];s['snap_family']=anchor['family'];s['is_snap_anchor']=True
        s['normal_z_up']=list(normal);s['tangent_z_up']=list(tangent)
    bpy.ops.object.select_all(action='SELECT')
    path=out/(ident+'.glb')
    bpy.ops.export_scene.gltf(filepath=str(path),export_format='GLB',use_selection=True,export_extras=True,export_animations=False)
    bpy.ops.wm.save_as_mainfile(filepath=str(out/(ident+'-source.blend')))
    return path

def render_export(path,pre,close_target=None,resolution=(768,672),front_positive_y=False):
    pre.mkdir(parents=True,exist_ok=True)
    bpy.ops.wm.read_factory_settings(use_empty=True);bpy.ops.import_scene.gltf(filepath=str(path))
    scene=bpy.context.scene;scene.render.engine='CYCLES';scene.cycles.samples=8;scene.cycles.use_denoising=True
    scene.render.resolution_x=resolution[0];scene.render.resolution_y=resolution[1];scene.render.resolution_percentage=100
    scene.world=bpy.data.worlds.new('Neutral review');scene.world.use_nodes=True
    scene.world.node_tree.nodes['Background'].inputs[0].default_value=(.075,.09,.11,1);scene.world.node_tree.nodes['Background'].inputs[1].default_value=.4
    scene.view_settings.view_transform='AgX'
    pts=[o.matrix_world@Vector(v) for o in scene.objects if o.type=='MESH' for v in o.bound_box]
    lo=Vector([min(p[i] for p in pts) for i in range(3)]);hi=Vector([max(p[i] for p in pts) for i in range(3)])
    center=(lo+hi)/2;span=max(hi-lo)
    ground=bpy.data.materials.new('Review floor');ground.diffuse_color=(.07,.08,.09,1)
    bpy.ops.mesh.primitive_plane_add(size=span*50,location=(0,0,lo.z-.02));bpy.context.object.data.materials.append(ground)
    for direction,power in [((1,-2,3),160),((-2,-1,1.5),100),((1,2,3),210)]:
        bpy.ops.object.light_add(type='AREA',location=center+Vector(direction)*span)
        o=bpy.context.object;o.data.energy=power*span*span;o.data.size=span*1.7;o.rotation_euler=(center-o.location).to_track_quat('-Z','Y').to_euler()
    bpy.ops.object.camera_add();cam=bpy.context.object;cam.data.type='ORTHO';scene.camera=cam
    views=[('front',(1,-2,1.0),center,span*1.35),('rear',(-1,2,.9),center,span*1.35),('closeup',(.6,-2,.6),Vector(close_target) if close_target else center,span*.70),('clay',(1,-2,1),center,span*1.35)]
    if front_positive_y:views=[(name,(-direction[0],-direction[1],direction[2]),target,scale) for name,direction,target,scale in views]
    clay=bpy.data.materials.new('Neutral clay');clay.use_nodes=True;clay.node_tree.nodes['Principled BSDF'].inputs['Base Color'].default_value=(.22,.25,.24,1);clay.node_tree.nodes['Principled BSDF'].inputs['Roughness'].default_value=.82
    evidence={}
    for name,direction,target,scale in views:
        scene.view_layers[0].material_override=clay if name=='clay' else None
        cam.location=target+Vector(direction)*span*2;cam.rotation_euler=(target-cam.location).to_track_quat('-Z','Y').to_euler();cam.data.ortho_scale=scale
        if name!='closeup':
            bpy.context.view_layer.update()
            projected=[world_to_camera_view(scene,cam,p) for p in pts]
            # Keep the chosen aim point while fitting asymmetric footprints.
            extent=2*max(max(abs(p.x-.5),abs(p.y-.5)) for p in projected)
            cam.data.ortho_scale*=extent*1.12
            bpy.context.view_layer.update()
            assert all(.001<p.x<.999 and .001<p.y<.999 for p in (world_to_camera_view(scene,cam,q) for q in pts)),'Review camera cropped the exported model'
        image=pre/(name+'.png');scene.render.filepath=str(image);bpy.ops.render.render(write_still=True)
        evidence[name]={'path':image.relative_to(ROOT).as_posix(),'sha256':hashlib.sha256(image.read_bytes()).hexdigest()}
    scene.view_layers[0].material_override=None
    (path.parent/'render-evidence.json').write_text(json.dumps({'asset_sha256':hashlib.sha256(path.read_bytes()).hexdigest(),'renders':evidence},indent=2))
    return evidence
