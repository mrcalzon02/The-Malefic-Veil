package veil;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Bounded index of placed Kenney street fixtures and Beckenburg ceiling bulbs. */
public final class UrbanLighting {
    public static final String ROOM_FIXTURE = "level_light_bare_bulb_worn";
    private static final String ROOM_ASSET = "beckenburg/" + ROOM_FIXTURE + ".glb";
    private static final String ROOM_ASSET_HASH =
        "667f0cea625077c360859656e4a574f4e8a330f738e76153c0419ef18ded3d23";

    public record Light(double x,double z,double y,double radius,double intensity,
                        String meshId,CityTraversal.Room room) {
        private double distanceSquared(double px,double py,double pz) {
            double dx=x-px,dy=y-py,dz=z-pz;
            return dx*dx+dy*dy+dz*dz;
        }
        public boolean reachesRoom(double px,double py,double pz) {
            return room==null || (room.contains(px,pz,-.035) &&
                py>=room.elevation()-.035 && py<=room.elevation()+2.81);
        }
    }

    private static final int CELL=12;
    private static final double ARM_REACH=.165;
    private static final double ARM_UNDERSIDE=.9138;
    private static final double ROOM_LAMP_SPACING=6;
    private static final double[] ROOM_LAMP_OFFSETS={0,.62,-.62,1.16,-1.16};
    // The stock glass occupies the bottom 150 mm of the hanging fixture.
    private static final double BULB_SOURCE_Y=-.546;
    private static GlbMesh roomFixtureMesh;
    private final Map<Long,List<Light>> buckets=new HashMap<>();
    private final CityTraversal layout;
    private final List<Light> lights;
    private final List<UrbanScene.ModelInstance> roomFixtures;
    private static long key(int x,int y){return ((long)x<<32)|(y&0xffffffffL);}

    public UrbanLighting(World world){
        Objects.requireNonNull(world);
        layout=world.cityTraversal;
        ArrayList<Light> all=new ArrayList<>();
        for(World.UrbanProp p:world.urbanProps){
            switch(p.model()){
                case "detail-light-single" ->
                    addStreet(all,p,0,ARM_UNDERSIDE,-ARM_REACH,10,1);
                case "detail-light-double" -> {
                    addStreet(all,p,0,ARM_UNDERSIDE,-ARM_REACH,10,.5);
                    addStreet(all,p,0,ARM_UNDERSIDE,ARM_REACH,10,.5);
                }
                case "detail-light-traffic" ->
                    addStreet(all,p,-.060,.931,-.436,7,1);
            }
        }
        var roomModels=new ArrayList<UrbanScene.ModelInstance>();
        for(CityTraversal.Room room:world.cityTraversal.rooms()){
            var use=room.plot().template().category();
            if(use!=CityLayout.Category.SAFE&&use!=CityLayout.Category.RESOURCE)continue;
            int spanX=Math.max(1,(int)Math.ceil((room.maxX()-room.minX())/ROOM_LAMP_SPACING));
            int spanZ=Math.max(1,(int)Math.ceil((room.maxY()-room.minY())/ROOM_LAMP_SPACING));
            double ceiling=room.ceiling();
            for(int i=0;i<spanX;i++)for(int j=0;j<spanZ;j++){
                double x=room.minX()+(i+.5)*(room.maxX()-room.minX())/spanX;
                double z=room.minY()+(j+.5)*(room.maxY()-room.minY())/spanZ;
                double[] mount=findRoomMount(world,room,x,z);
                if(mount==null)continue;
                roomModels.add(new UrbanScene.ModelInstance(
                    ROOM_FIXTURE,mount[0],mount[1],0,1,1,ceiling));
                add(all,new Light(mount[0],mount[1],ceiling+BULB_SOURCE_Y,6.5,.62,ROOM_FIXTURE,room));
            }
        }
        lights=List.copyOf(all);
        roomFixtures=List.copyOf(roomModels);
    }

    private static double[] findRoomMount(World world,CityTraversal.Room room,double x,double z){
        for(double dz:ROOM_LAMP_OFFSETS)for(double dx:ROOM_LAMP_OFFSETS){
            double px=x+dx,pz=z+dz;
            if(!room.contains(px,pz,.50))continue;
            if(room.level()==0&&world.city.tile((int)px,(int)pz)!=0)continue;
            boolean shaft=false;
            for(var stair:world.cityTraversal.stairs(room.plot())){
                if(stair.lowerLevel()==room.level()&&stair.openingContains(px,pz,.25)){
                    shaft=true;
                    break;
                }
            }
            if(!shaft)return new double[]{px,pz};
        }
        return null;
    }

    private void addStreet(List<Light> all,World.UrbanProp prop,
                           double localX,double localY,double localZ,double radius,double intensity){
        double cos=Math.cos(prop.heading()),sin=Math.sin(prop.heading());
        double x=prop.x()+(localX*cos-localZ*sin)*prop.scale();
        double z=prop.y()+(localX*sin+localZ*cos)*prop.scale();
        double y=prop.heightOffset()+localY*prop.scale();
        add(all,new Light(x,z,y,radius,intensity,prop.model(),null));
    }

    private void add(List<Light> all,Light light){
        all.add(light);
        int bx=(int)Math.floor(light.x()/CELL),by=(int)Math.floor(light.z()/CELL);
        buckets.computeIfAbsent(key(bx,by),unused->new ArrayList<>()).add(light);
    }

    public List<Light> lights(){return lights;}
    public List<UrbanScene.ModelInstance> roomFixtures(){return roomFixtures;}
    public List<Light> nearby(double x,double z,int limit){
        return nearest(x,Double.NaN,z,limit);
    }
    /** While inside, favor the fixtures serving this floor. Outside, reserve the path lighting. */
    public List<Light> nearby(double x,double y,double z,int limit){
        if(!Double.isFinite(y))throw new IllegalArgumentException("Invalid light height");
        return nearest(x,y,z,limit);
    }
    private List<Light> nearest(double x,double y,double z,int limit){
        if(!Double.isFinite(x)||!Double.isFinite(z)||limit<0||limit>16)
            throw new IllegalArgumentException("Light query outside limits");
        if(limit==0)return List.of();
        boolean spatial=Double.isFinite(y);
        int bx=(int)Math.floor(x/CELL),by=(int)Math.floor(z/CELL);
        List<Light> found=new ArrayList<>();
        for(int yy=by-2;yy<=by+2;yy++)for(int xx=bx-2;xx<=bx+2;xx++){
            var row=buckets.get(key(xx,yy));
            if(row==null)continue;
            for(Light light:row)
                if(light.distanceSquared(x,spatial?y:light.y(),z)<35*35)found.add(light);
        }
        boolean inside=spatial&&found.stream().anyMatch(light->light.room()!=null&&
            light.reachesRoom(x,y,z));
        found.sort(Comparator.comparingDouble(l->{
            double distance=l.distanceSquared(x,spatial?y:l.y(),z);
            if(!spatial)return distance;
            if(l.room()==null)return distance+(inside?54:0);
            if(l.reachesRoom(x,y,z))return distance*.6;
            return distance+85;
        }));
        return List.copyOf(found.subList(0,Math.min(limit,found.size())));
    }

    /** Legacy renderer samples a bounded set of point lights at each face center. */
    double brightnessAt(List<Light> nearby,double x,double y,double z,double streetStrength){
        double output=0;
        var room=layout.roomAt((int)Math.floor(y/CityLayout.SECTION),x,z);
        boolean enclosed=room!=null&&room.contains(x,z,.12)&&y<room.ceiling()+.02;
        for(Light light:nearby){
            boolean indoor=light.room()!=null;
            if(indoor?!light.reachesRoom(x,y,z):enclosed||streetStrength==0||y>light.y()+.18)continue;
            double d=light.distanceSquared(x,y,z);
            if(d>=light.radius()*light.radius())continue;
            double edge=Math.min(1,2*(1-Math.sqrt(d)/light.radius()));
            double strength=indoor?1.27:1.9*streetStrength;
            output+=edge*light.intensity()*strength/(1+.055*d);
        }
        return output;
    }

    /** Returns only glazing already within the stock prism or bulb. Frame pixels keep their texture. */
    public static int lensType(String model,GlbMesh.Triangle face){
        if(ROOM_FIXTURE.equals(model))
            return Math.max(face.ay(),Math.max(face.by(),face.cy()))<-.468f?2:0;
        if(!model.equals("detail-light-single")&&!model.equals("detail-light-double"))return 0;
        return Math.abs(face.ay()-ARM_UNDERSIDE)<.0001&&
            Math.abs(face.by()-ARM_UNDERSIDE)<.0001&&Math.abs(face.cy()-ARM_UNDERSIDE)<.0001&&
            Math.min(Math.abs(face.az()),Math.min(Math.abs(face.bz()),Math.abs(face.cz())))>.085?1:0;
    }

    public static synchronized GlbMesh roomFixtureMesh()throws IOException {
        if(roomFixtureMesh!=null)return roomFixtureMesh;
        Path local=Path.of("assets/game",ROOM_ASSET);
        byte[] bytes;
        if(Files.isRegularFile(local)) bytes=Files.readAllBytes(local);
        else try(InputStream stream=UrbanLighting.class.getResourceAsStream("/"+ROOM_ASSET)){
            if(stream==null)throw new IOException("Missing Beckenburg ceiling fixture");
            bytes=stream.readNBytes(50000);
        }
        try{
            String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if(!ROOM_ASSET_HASH.equals(digest))throw new IOException("Beckenburg ceiling fixture bytes changed");
        }catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
        roomFixtureMesh=GlbMesh.read(bytes);
        return roomFixtureMesh;
    }
}
