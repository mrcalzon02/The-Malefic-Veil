"""Bounded organic surface finishing for staged GLB candidates, never approved art.

Blender --factory-startup -b --python ... -- candidate.glb asset-id
Refuses uncontracted organic parts. Keeps a pre-repair copy and exports only
the imported asset. Does not bridge genuine anatomical gaps or invent texture art.
"""
import bpy
import bmesh
import json
import shutil
import sys
import tempfile
from pathlib import Path

ROOT=Path(__file__).resolve().parents[1]

def cleanup(obj,drop_fraction=.0002):
    mesh=obj.data
    bm=bmesh.new();bm.from_mesh(mesh)
    bmesh.ops.remove_doubles(bm,verts=list(bm.verts),dist=.000005)
    # Surface continuity is through edges, not point contacts. Remove tiny
    # remeshing flakes even when they touch the main body at one welded vertex.
    unseen=set(bm.faces);groups=[]
    while unseen:
        seed=unseen.pop();component={seed};stack=[seed]
        while stack:
            current=stack.pop()
            for edge in current.edges:
                for face in edge.link_faces:
                    if face in unseen:unseen.remove(face);component.add(face);stack.append(face)
        groups.append(component)
    weighted=[]
    for g in groups:
        weighted.append((sum(f.calc_area() for f in g),g))
    total=sum(a for a,g in weighted)
    doomed=[f for a,g in weighted if a<total*drop_fraction for f in g]
    if doomed:bmesh.ops.delete(bm,geom=doomed,context='FACES')
    loose=[v for v in bm.verts if not v.link_faces]
    if loose:bmesh.ops.delete(bm,geom=loose,context='VERTS')
    bmesh.ops.dissolve_degenerate(bm,edges=list(bm.edges),dist=.000001)
    holes=[e for e in bm.edges if e.is_boundary]
    if holes:bmesh.ops.holes_fill(bm,edges=holes,sides=8)
    bmesh.ops.recalc_face_normals(bm,faces=list(bm.faces))
    bm.to_mesh(mesh);bm.free();mesh.update()
    return len(doomed)

def main():
    args=sys.argv[sys.argv.index('--')+1:]
    path=(ROOT/args[0]).resolve()
    staging=(ROOT/'build/candidates').resolve()
    if not path.is_relative_to(staging):raise ValueError('Repair only staged candidate GLBs')
    tempfile.tempdir=str(path.parent)
    contract=json.loads((ROOT/'data/structure-continuity-contracts.json').read_text())[args[1]]
    backup=path.with_suffix('.pre-repair.glb')
    if not backup.exists():shutil.copy2(path,backup)
    bpy.ops.wm.read_factory_settings(use_empty=True)
    bpy.ops.import_scene.gltf(filepath=str(path))
    for group in contract['continuous_surfaces']:
        obj=bpy.data.objects.get(group['mesh'])
        if obj is None:raise ValueError('Missing surface; requires redesign: '+group['mesh'])
        count=cleanup(obj)
        print('REMOVED_NUMERICAL_DEBRIS',obj.name,count)
        # Smooth shared normals, preserving the actual existing silhouette.
        for p in obj.data.polygons:p.use_smooth=True
        # Bounded detail reduction; requires a later geometry and visual check.
        obj.data.calc_loop_triangles()
        target=160000 if '--keep-budget' in args else 30000 if 'Tree' in obj.name else 7000
        if len(obj.data.loop_triangles)>target:
            bpy.context.view_layer.objects.active=obj
            dec=obj.modifiers.new('Bounded refinement budget','DECIMATE')
            dec.ratio=target/len(obj.data.loop_triangles)
            bpy.ops.object.modifier_apply(modifier=dec.name)
            cleanup(obj)
    bpy.ops.object.select_all(action='SELECT')
    bpy.ops.export_scene.gltf(filepath=str(path),export_format='GLB',use_selection=True,export_extras=True,export_animations=False)
    print('REPAIRED_CANDIDATE_REQUIRES_REINSPECTION',path)

if __name__=='__main__':main()
