package veil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static veil.GlbMesh.get;
import static veil.GlbMesh.list;
import static veil.GlbMesh.num;
import static veil.GlbMesh.obj;
import static veil.GlbMesh.val;

/** The arsenal GLBs use rigid nodes and can share a mesh across more than one node. */
public final class RigidGlb {
    private static final float[] WORLD_AXIS={
        0,0,1,0, 0,1,0,0, -1,0,0,0, 0,0,0,1
    };
    private record Node(int parent,int mesh,String name,float[] translation,float[] rotation,float[] scale) {}
    record WorldSocket(float x,float y,float z) {}
    private record Track(int node,String path,float[] time,float[][] value,boolean step) {
        float[] at(float seconds){
            int exact=Arrays.binarySearch(time,seconds);
            if(exact>=0)return value[exact];
            int upper=-exact-1;
            if(upper==0)return value[0];
            if(upper==time.length||step)return value[upper-1];
            int lower=upper-1;
            float alpha=(seconds-time[lower])/(time[upper]-time[lower]);
            float[] a=value[lower],b=value[upper];
            float wa=1-alpha,wb=alpha;
            if(path.equals("rotation")){
                float dot=a[0]*b[0]+a[1]*b[1]+a[2]*b[2]+a[3]*b[3];
                if(Math.abs(dot)<.9995f){
                    double angle=Math.acos(Math.abs(dot));
                    double sin=Math.sin(angle);
                    wa=(float)(Math.sin((1-alpha)*angle)/sin);
                    wb=(float)(Math.sin(alpha*angle)/sin);
                }
                if(dot<0)wb=-wb;
            }
            float[] result=new float[a.length];
            for(int i=0;i<result.length;i++)result[i]=a[i]*wa+b[i]*wb;
            return result;
        }
    }
    private record Clip(float start,float end,List<Track> tracks) {}
    private final List<Node> nodes;
    private final List<GlbMesh> parts;
    private final Map<String,Clip> clips;
    private final GlbMesh rest;

    private RigidGlb(List<Node> nodes,List<GlbMesh> parts,Map<String,Clip> clips){
        this.nodes=List.copyOf(nodes);
        this.parts=List.copyOf(parts);
        this.clips=Map.copyOf(clips);
        rest=flatten("",0);
    }

    public static RigidGlb read(byte[] bytes)throws IOException {
        var document=GlbMesh.document(bytes);
        var root=document.root();
        List<Object> srcNodes=list(root.get("nodes"));
        if(srcNodes.isEmpty()||srcNodes.size()>256)throw new IOException("Unsupported rigid GLB node count");
        List<GlbMesh> geometry=GlbMesh.geometry(document,null,true);
        List<GlbMesh> parts=new ArrayList<>();
        List<Node> nodes=new ArrayList<>();
        boolean[] visited=new boolean[srcNodes.size()];
        int[] nodeIndices=new int[srcNodes.size()];
        Arrays.fill(nodeIndices,-1);
        var scene=obj(get(list(root.get("scenes")),val(root,"scene",0)));
        for(Object rootNode:list(scene.get("nodes")))
            visit(num(rootNode),-1,srcNodes,geometry,nodes,parts,visited,nodeIndices);
        if(parts.isEmpty())throw new IOException("Missing rigid GLB geometry");
        Map<String,Clip> clips=new LinkedHashMap<>();
        for(Object animation:list(root.getOrDefault("animations",List.of()))){
            var anim=obj(animation);
            String name=String.valueOf(anim.get("name"));
            List<Object> samplers=list(anim.get("samplers"));
            List<Track> tracks=new ArrayList<>();
            float start=Float.POSITIVE_INFINITY,end=Float.NEGATIVE_INFINITY;
            for(Object channel:list(anim.get("channels"))){
                var ch=obj(channel);
                var target=obj(ch.get("target"));
                int source=val(target,"node",-1);
                if(source<0||source>=nodeIndices.length||nodeIndices[source]<0)
                    throw new IOException("Invalid GLB animation target");
                var sampler=obj(get(samplers,val(ch,"sampler",-1)));
                String interpolation=String.valueOf(sampler.getOrDefault("interpolation","LINEAR"));
                if(!interpolation.equals("LINEAR")&&!interpolation.equals("STEP"))
                    throw new IOException("Unexpected rigid GLB interpolation "+interpolation);
                String path=String.valueOf(target.get("path"));
                int width=switch(path){
                    case "translation","scale"->3;
                    case "rotation"->4;
                    default->throw new IOException("Unknown rigid GLB channel "+path);
                };
                float[][] input=accessor(document,val(sampler,"input",-1),1);
                float[][] output=accessor(document,val(sampler,"output",-1),width);
                if(input.length!=output.length)throw new IOException("Unpaired GLB animation keys");
                float[] time=new float[input.length];
                for(int i=0;i<time.length;i++){
                    time[i]=input[i][0];
                    if(i>0&&time[i]<=time[i-1])throw new IOException("Unsorted GLB animation times");
                }
                start=Math.min(start,time[0]);
                end=Math.max(end,time[time.length-1]);
                tracks.add(new Track(nodeIndices[source],path,time,output,interpolation.equals("STEP")));
            }
            if(tracks.isEmpty()||clips.putIfAbsent(name,new Clip(start,end,List.copyOf(tracks)))!=null)
                throw new IOException("Missing or duplicate rigid GLB clip "+name);
        }
        return new RigidGlb(nodes,parts,clips);
    }

    private static void visit(int index,int parent,List<Object> srcNodes,List<GlbMesh> geometry,
                              List<Node> nodes,List<GlbMesh> parts,boolean[] visited,
                              int[] nodeIndices)throws IOException{
        var data=obj(get(srcNodes,index));
        if(visited[index])throw new IOException("Repeated rigid GLB node "+index);
        if(data.containsKey("matrix")||data.containsKey("skin"))
            throw new IOException("Arsenal GLBs require decomposed rigid nodes");
        visited[index]=true;
        int localIndex=nodes.size();
        nodeIndices[index]=localIndex;
        int mesh=-1;
        if(data.containsKey("mesh")){
            int model=val(data,"mesh",-1);
            if(model<0||model>=geometry.size())throw new IOException("Invalid rigid node mesh");
            mesh=parts.size();
            parts.add(geometry.get(model));
        }
        nodes.add(new Node(parent,mesh,data.get("name") instanceof String name?name:"",
            vector(data,"translation",new float[]{0,0,0}),
            vector(data,"rotation",new float[]{0,0,0,1}),
            vector(data,"scale",new float[]{1,1,1})));
        for(Object child:list(data.getOrDefault("children",List.of())))
            visit(num(child),localIndex,srcNodes,geometry,nodes,parts,visited,nodeIndices);
    }

    private static float[] vector(Map<String,Object> data,String key,float[] fallback)throws IOException{
        if(!data.containsKey(key))return fallback;
        List<Object> raw=list(data.get(key));
        if(raw.size()!=fallback.length)throw new IOException("Invalid rigid transform "+key);
        for(int i=0;i<raw.size();i++){
            fallback[i]=GlbMesh.number(raw.get(i));
            if(!Float.isFinite(fallback[i]))throw new IOException("Nonfinite rigid transform");
        }
        return fallback;
    }
    private static float[][] accessor(GlbMesh.Document document,int index,int width)throws IOException{
        var a=obj(get(list(document.root().get("accessors")),index));
        String type=width==1?"SCALAR":"VEC"+width;
        if(val(a,"componentType",0)!=5126||!type.equals(a.get("type")))
            throw new IOException("Invalid rigid animation accessor");
        int count=val(a,"count",0);
        if(count<1||count>2048)throw new IOException("Invalid GLB animation sample count");
        List<Object> views=list(document.root().get("bufferViews"));
        ByteBuffer bin=ByteBuffer.wrap(document.bin()).order(ByteOrder.LITTLE_ENDIAN);
        int start=GlbMesh.offset(a,views,bin.limit(),width*4);
        int step=GlbMesh.stride(a,views,width*4);
        float[][] values=new float[count][width];
        for(int i=0;i<count;i++)for(int j=0;j<width;j++){
            values[i][j]=bin.getFloat(start+i*step+j*4);
            if(!Float.isFinite(values[i][j]))throw new IOException("Nonfinite GLB animation sample");
        }
        return values;
    }
    public List<GlbMesh> parts(){return parts;}
    public GlbMesh rest(){return rest;}
    /** The marker's origin in the same Y-up axes as the exported world mesh. */
    WorldSocket restSocket(String name){
        float[][] assembled=new float[nodes.size()][];
        WorldSocket found=null;
        for(int i=0;i<nodes.size();i++){
            Node node=nodes.get(i);
            float[] local=matrix(node.translation(),node.rotation(),node.scale());
            assembled[i]=node.parent()<0?local:multiply(assembled[node.parent()],local);
            if(node.name().equals(name)){
                if(found!=null)return null;
                float[] world=multiply(WORLD_AXIS,assembled[i]);
                if(!Float.isFinite(world[12])||!Float.isFinite(world[13])||!Float.isFinite(world[14]))
                    return null;
                found=new WorldSocket(world[12],world[13],world[14]);
            }
        }
        return found;
    }
    public GlbMesh flatten(String clip,double progress){
        float[][] transforms=transforms(clip,progress);
        for(int i=0;i<transforms.length;i++)transforms[i]=multiply(WORLD_AXIS,transforms[i]);
        return GlbMesh.combineRigid(parts,transforms);
    }

    /** GLB native +X-forward matrices, column-major for OpenGL. */
    public float[][] transforms(String name,double progress){
        float[][] translations=new float[nodes.size()][],rotations=new float[nodes.size()][],
            scales=new float[nodes.size()][],assembled=new float[nodes.size()][],
            partTransforms=new float[parts.size()][];
        for(int i=0;i<nodes.size();i++){
            Node node=nodes.get(i);
            translations[i]=node.translation();
            rotations[i]=node.rotation();
            scales[i]=node.scale();
        }
        Clip clip=clips.get(name);
        if(clip!=null){
            float seconds=clip.start()+(clip.end()-clip.start())*(float)Math.max(0,Math.min(1,progress));
            for(Track track:clip.tracks()){
                float[] value=track.at(seconds);
                switch(track.path()){
                    case "rotation"->rotations[track.node()]=value;
                    case "translation"->translations[track.node()]=value;
                    case "scale"->scales[track.node()]=value;
                }
            }
        }
        for(int i=0;i<nodes.size();i++){
            Node node=nodes.get(i);
            float[] local=matrix(translations[i],rotations[i],scales[i]);
            assembled[i]=node.parent()<0?local:multiply(assembled[node.parent()],local);
            if(node.mesh()>=0)partTransforms[node.mesh()]=assembled[i];
        }
        return partTransforms;
    }

    static float[] matrix(float[] t,float[] q,float[] s){
        float x=q[0],y=q[1],z=q[2],w=q[3];
        float norm=x*x+y*y+z*z+w*w;
        float d=norm>1e-10f?2/norm:0;
        return new float[]{
            (1-d*(y*y+z*z))*s[0],d*(x*y+z*w)*s[0],d*(x*z-y*w)*s[0],0,
            d*(x*y-z*w)*s[1],(1-d*(x*x+z*z))*s[1],d*(y*z+x*w)*s[1],0,
            d*(x*z+y*w)*s[2],d*(y*z-x*w)*s[2],(1-d*(x*x+y*y))*s[2],0,
            t[0],t[1],t[2],1
        };
    }
    static float[] multiply(float[] a,float[] b){
        float[] result=new float[16];
        for(int column=0;column<16;column+=4)for(int row=0;row<4;row++)
            result[column+row]=a[row]*b[column]+a[4+row]*b[column+1]+
                a[8+row]*b[column+2]+a[12+row]*b[column+3];
        return result;
    }
}
