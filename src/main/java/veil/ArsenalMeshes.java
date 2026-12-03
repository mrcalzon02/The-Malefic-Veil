package veil;

import java.awt.Color;
import java.awt.Graphics2D;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** Shared weapon meshes, authored rigid clips and software first-person projection. */
public final class ArsenalMeshes {
    private static final String REVIEW_CATALOG="data/weapon-refinement-progress.json";
    private static final Map<String,Approval> APPROVED=approved();
    private static final Map<Integer,Model> MODELS=new HashMap<>();
    private final Map<String,GlbMesh> world=new HashMap<>();
    private record Approval(String file,String sha256) {}
    private record Model(String file,RigidGlb mesh,RigidGlb.WorldSocket rightGrip) {}
    public record Motion(String clip,double progress) {}

    private static byte[] read(String source,String resource)throws IOException {
        Path local=Path.of(source);
        if(Files.isRegularFile(local))return Files.readAllBytes(local);
        try(InputStream in=ArsenalMeshes.class.getResourceAsStream(resource)){
            return in==null?null:in.readAllBytes();
        }
    }

    private static Map<String,Approval> approved(){
        try{
            byte[] raw=read(REVIEW_CATALOG,"/"+REVIEW_CATALOG);
            if(raw==null)return Map.of();
            var root=GlbMesh.obj(new GlbMesh.Parser(new String(raw,StandardCharsets.UTF_8)).parse());
            Map<String,Approval> approvals=new HashMap<>();
            for(Object entry:GlbMesh.list(root.get("weapons"))){
                var row=GlbMesh.obj(entry);
                if(!"REFINED_PROTOTYPE".equals(row.get("status")))continue;
                String id=String.valueOf(row.get("weapon_id"));
                String asset=String.valueOf(row.get("asset"));
                String sha=String.valueOf(row.get("sha256"));
                if(!id.matches("w[0-9]{2}-[a-z0-9-]+")||!sha.matches("[0-9a-f]{64}")||
                    !asset.startsWith("assets/game/arsenal-refined-approved/"+id+"-"))
                    throw new IOException("Invalid approved arsenal reference "+id);
                String file=asset.substring("assets/game/".length());
                if(!file.matches("arsenal-refined-approved/w[0-9]{2}-[a-z0-9-]+\\.glb"))
                    throw new IOException("Invalid approved arsenal file "+id);
                approvals.put(id,new Approval(file,sha));
            }
            return Map.copyOf(approvals);
        }catch(IOException ex){throw new IllegalStateException("Invalid arsenal review catalog",ex);}
    }

    private static String sha256(byte[] bytes){
        try{
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        }catch(NoSuchAlgorithmException ex){throw new AssertionError(ex);}
    }

    private static Model load(int weapon){
        String id=ArsenalCatalog.get(weapon).id();
        try{
            Approval approved=APPROVED.get(id);
            if(approved!=null){
                String file=approved.file();
                byte[] raw=read("assets/game/"+file,"/"+file);
                if(raw!=null&&sha256(raw).equals(approved.sha256())){
                    RigidGlb mesh=RigidGlb.read(raw);
                    return new Model(file,mesh,mesh.restSocket(id+"__hand_R_SOCKET"));
                }
            }
            String file="arsenal/"+id+".glb";
            byte[] raw=read("assets/game/"+file,"/"+file);
            if(raw==null)throw new IOException("Missing authored arsenal GLB "+file);
            return new Model(file,RigidGlb.read(raw),null);
        }catch(IOException ex){throw new IllegalStateException("Authored arsenal unavailable for "+id,ex);}
    }

    private static synchronized Model asset(int weapon){return MODELS.computeIfAbsent(weapon,ArsenalMeshes::load);}
    public static String sourceAsset(int weapon){return asset(weapon).file();}
    public static RigidGlb authored(int weapon){return asset(weapon).mesh();}
    RigidGlb.WorldSocket worldRightGrip(int weapon){return asset(weapon).rightGrip();}
    public Map<String,GlbMesh> worldModels(){return Collections.unmodifiableMap(world);}
    public String worldId(int w){
        String id=ArsenalCatalog.get(w).id();
        world.computeIfAbsent(id,key->authored(w).rest());
        return id;
    }
    public GlbMesh posed(int w,int action,double phase){
        RigidGlb weapon=authored(w);
        String clip=clip(action);
        return clip.isEmpty()?weapon.rest():weapon.flatten(clip,phase);
    }
    private static String clip(int action){
        return switch(action){
            case 1 -> "fire";
            case 3 -> "reload";
            case 4 -> "alternate";
            default -> "";
        };
    }
    public static Motion motion(int weapon,int action,long age){
        var definition=ArsenalCatalog.get(weapon);
        int duration=switch(action){
            case 1 -> Math.min(400,definition.primary().cooldown());
            case 3 -> definition.reloadMs();
            case 4 -> Math.min(400,definition.alternate().cooldown());
            default -> 0;
        };
        if(duration<=0||age>=duration)return new Motion("",0);
        return new Motion(clip(action),Math.max(0,age)/(double)duration);
    }
    private record Face(int[] x,int[] y,int rgb,double depth){}
    public void draw(Graphics2D g,int w,ArsenalSystems.View state,long actionAge,int width,int height,double bob){
        Motion motion=motion(w,state==null?0:state.action(),actionAge);
        RigidGlb source=authored(w);
        GlbMesh mesh=motion.clip().isEmpty()?source.rest():source.flatten(motion.clip(),motion.progress());
        float[] bounds=mesh.bounds();double scale=.8/Math.max(1,(bounds[5]-bounds[2])/1.05);
        java.util.List<Face> faces=new ArrayList<>();
        for(var t:mesh.triangles()){
            float[][] v={{t.ax(),t.ay(),t.az()},{t.bx(),t.by(),t.bz()},{t.cx(),t.cy(),t.cz()}};int[] x=new int[3],y=new int[3];double zsum=0;
            for(int i=0;i<3;i++){double f=v[i][2]*scale,z=Math.max(.20,.95+f),r=.20+v[i][0]*scale-f*.23,u=-.28+v[i][1]*scale+f*.12;x[i]=(int)(width*.5+r/z*height*.95);y[i]=(int)(height*.52-u/z*height*.95+bob);zsum+=z;}
            double ax=t.bx()-t.ax(),ay=t.by()-t.ay(),az=t.bz()-t.az(),bx=t.cx()-t.ax(),by=t.cy()-t.ay(),bz=t.cz()-t.az();double nx=ay*bz-az*by,ny=az*bx-ax*bz,nz=ax*by-ay*bx,norm=Math.sqrt(nx*nx+ny*ny+nz*nz);double light=norm<1e-8?.7:.65+.35*Math.abs((nx*.3+ny*.8-nz*.4)/norm);
            int c=t.rgb();int rgb=((int)((c>>16&255)*light)<<16)|((int)((c>>8&255)*light)<<8)|(int)((c&255)*light);faces.add(new Face(x,y,rgb,zsum/3));
        }faces.sort((a,b)->Double.compare(b.depth,a.depth));for(Face f:faces){g.setColor(new Color(f.rgb));g.fillPolygon(f.x,f.y,3);}
    }
}
