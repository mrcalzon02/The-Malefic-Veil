package veil;

import java.util.*;

/** A small bounded light index, sourced only from actual placed Kenney fixtures. */
public final class UrbanLighting {
    public record Light(double x,double z,double y,double radius,double intensity,String meshId) {}
    private static final int CELL=12;
    // Centers on the two original GLB arm undersides, measured in source units.
    private static final double ARM_REACH=.165;
    private static final double ARM_UNDERSIDE=.9138;
    private final Map<Long,List<Light>> buckets=new HashMap<>();
    private final List<Light> lights;
    private static long key(int x,int y){return ((long)x<<32)|(y&0xffffffffL);}
    public UrbanLighting(World world){
        Objects.requireNonNull(world);
        ArrayList<Light> all=new ArrayList<>();
        for(World.UrbanProp p:world.urbanProps){
            switch(p.model()){
                case "detail-light-single" ->
                    add(all,p,0,ARM_UNDERSIDE,-ARM_REACH,10,1);
                case "detail-light-double" -> {
                    add(all,p,0,ARM_UNDERSIDE,-ARM_REACH,10,.5);
                    add(all,p,0,ARM_UNDERSIDE,ARM_REACH,10,.5);
                }
                case "detail-light-traffic" ->
                    add(all,p,-.060,.931,-.436,7,1);
            }
        }
        lights=List.copyOf(all);
    }

    private void add(List<Light> all,World.UrbanProp prop,
                     double localX,double localY,double localZ,double radius,double intensity){
        double cos=Math.cos(prop.heading()),sin=Math.sin(prop.heading());
        double x=prop.x()+(localX*cos-localZ*sin)*prop.scale();
        double z=prop.y()+(localX*sin+localZ*cos)*prop.scale();
        double y=prop.heightOffset()+localY*prop.scale();
        Light fixture=new Light(x,z,y,radius,intensity,prop.model());
        all.add(fixture);
        int bx=(int)Math.floor(x/CELL),by=(int)Math.floor(z/CELL);
        buckets.computeIfAbsent(key(bx,by),k->new ArrayList<>()).add(fixture);
    }
    public List<Light> lights(){return lights;}
    /** Nearest eight only: hard bound on fragment shader work. */
    public List<Light> nearby(double x,double z,int limit){
        if(!Double.isFinite(x)||!Double.isFinite(z)||limit<0||limit>16)
            throw new IllegalArgumentException("Light query outside limits");
        int bx=(int)Math.floor(x/CELL),by=(int)Math.floor(z/CELL);
        List<Light> found=new ArrayList<>();
        for(int yy=by-2;yy<=by+2;yy++)for(int xx=bx-2;xx<=bx+2;xx++){
            List<Light> row=buckets.get(key(xx,yy));
            if(row==null)continue;
            for(Light light:row){
                double dx=light.x()-x,dz=light.z()-z;
                if(dx*dx+dz*dz<35*35)found.add(light);
            }
        }
        found.sort(Comparator.comparingDouble(l->{
            double dx=l.x()-x,dz=l.z()-z;
            return dx*dx+dz*dz;
        }));
        return List.copyOf(found.subList(0,Math.min(limit,found.size())));
    }
}
