package veil;

import java.io.IOException;
import java.util.*;

/** License-selected Kenney source models; uses the host's exact tile/prop positions. */
public final class UrbanScene {
    public record ModelInstance(String model,double x,double y,double heading,double scale,
                                double opacity,double heightOffset){
        public ModelInstance(String model,double x,double y,double heading,double scale){
            this(model,x,y,heading,scale,1,0);
        }
        public ModelInstance(String model,double x,double y,double heading,double scale,double opacity){
            this(model,x,y,heading,scale,opacity,0);
        }
    }
    private static final String[] IDS={
        "road-asphalt-straight","detail-barrier-type-a","detail-bench",
        "truck-green","truck-grey","truck-green-cargo","truck-grey-cargo",
        "pallet","pallet-small","detail-dumpster-closed","detail-light-single"
    };
    private final Map<String,GlbMesh> models=new LinkedHashMap<>();
    private final List<ModelInstance> positions;
    private final CityStreetWear.Plan streetWear;
    private final UrbanLighting lighting;
    private final UrbanInstanceBatches instanceBatches;
    private static final int BUCKET=12;
    private final Map<Long,List<ModelInstance>> spatial=new HashMap<>();
    private static long bucketId(int x,int y){return ((long)x<<32)|(y&0xffffffffL);}
    public UrbanScene(World city)throws IOException{
        this(city,List.of());
    }
    /** Append render-only *continental* scenery outside the still-authoritative city. */
    public UrbanScene(World city,List<World.UrbanProp> extraScenery)throws IOException{
        Objects.requireNonNull(extraScenery);
        streetWear = CityStreetWear.generate(city);
        lighting = new UrbanLighting(city);
        KenneyAssetPack pack=KenneyAssetPack.load();
        Set<String> used=new LinkedHashSet<>(Arrays.asList(IDS));
        for(World.UrbanProp p:city.urbanProps)used.add(p.model());
        for(World.UrbanProp p:city.roomFurnishings())used.add(p.model());
        for(World.UrbanProp p:extraScenery)used.add(p.model());
        for (var prop : streetWear.sourceProps()) used.add(prop.model());
        GGBotCarPack cars=GGBotCarPack.available()?GGBotCarPack.required():null;
        for(String id:used){
            if(CityStructures.isPanel(id)||CityStructures.isDeck(id)||CityStructures.isUpperWindow(id)||
                CityStructures.isStair(id))
                models.put(id,CityStructures.mesh(id));
            else if(CityFurniturePack.contains(id))
                models.put(id,CityFurniturePack.model(id));
            else if(pack.modelNames().contains(id+".glb"))
                models.put(id,GlbMesh.asset(id));
            else if(cars!=null&&cars.names().contains(id))
                models.put(id,cars.model(id));
            else throw new IOException("Generated unlicensed/unavailable urban model "+id);
        }
        if(!lighting.roomFixtures().isEmpty())
            models.put(UrbanLighting.ROOM_FIXTURE,UrbanLighting.roomFixtureMesh());
        List<ModelInstance> items=new ArrayList<>();
        for(World.UrbanProp p:city.urbanProps){
            String model=p.model();
            boolean parkedLoad=p.solid() &&
                (model.equals("truck-green-cargo")||model.equals("truck-grey-cargo"));
            String body=parkedLoad?model.substring(0,model.length()-"-cargo".length()):model;
            items.add(new ModelInstance(body,p.x(),p.y(),p.heading(),p.scale(),1,p.heightOffset()));
            // Keep the seeded hulk and its salvage ID in the host world. The
            // standalone GLB is only the crate, so draw it on the stock rear deck.
            if(parkedLoad)items.add(TruckView.mountedCargo(model,p.x(),p.y(),p.heading(),
                p.scale(),p.heightOffset()));
        }
        for(World.UrbanProp p:extraScenery)
            items.add(new ModelInstance(p.model(),p.x(),p.y(),p.heading(),p.scale(),1,p.heightOffset()));
        for (var prop : streetWear.sourceProps()) items.add(prop.instance());
        items.addAll(lighting.roomFixtures());
        for(World.UrbanProp p:city.roomFurnishings())
            items.add(new ModelInstance(p.model(),p.x(),p.y(),p.heading(),p.scale(),1,p.heightOffset()));
        positions=List.copyOf(items);
        instanceBatches=new UrbanInstanceBatches(models,positions);
        for(ModelInstance item:positions){
            int bx=(int)Math.floor(item.x()/BUCKET),by=(int)Math.floor(item.y()/BUCKET);
            spatial.computeIfAbsent(bucketId(bx,by),k->new ArrayList<>()).add(item);
        }
    }
    public Map<String,GlbMesh> models(){return Collections.unmodifiableMap(models);}
    public List<ModelInstance> instances(){return positions;}
    public CityStreetWear.Plan streetWear(){return streetWear;}
    public UrbanLighting lighting(){return lighting;}
    public static boolean isRoof(ModelInstance instance){
        return CityStructures.hasRoof(instance.model(), instance.heightOffset());
    }
    /** Reused source geometry plus compact per-mesh instance transforms for GPU backends. */
    public UrbanInstanceBatches batches(){return instanceBatches;}
    /** Spatially bounded candidates; distant city meshes are never visited each render tick. */
    public List<ModelInstance> nearby(double x,double y,double distance){
        if(!Double.isFinite(x)||!Double.isFinite(y)||!Double.isFinite(distance)||
           distance<0||distance>260)throw new IllegalArgumentException("Invalid visual radius");
        int lowX=(int)Math.floor((x-distance)/BUCKET),highX=(int)Math.floor((x+distance)/BUCKET);
        int lowY=(int)Math.floor((y-distance)/BUCKET),highY=(int)Math.floor((y+distance)/BUCKET);
        List<ModelInstance> result=new ArrayList<>();
        for(int by=lowY;by<=highY;by++)for(int bx=lowX;bx<=highX;bx++){
            List<ModelInstance> bucket=spatial.get(bucketId(bx,by));
            if(bucket!=null)for(ModelInstance item:bucket){
                double dx=item.x()-x,dy=item.y()-y;
                if(dx*dx+dy*dy<=distance*distance)result.add(item);
            }
        }
        result.sort(Comparator.comparingDouble(item->
            (item.x()-x)*(item.x()-x)+(item.y()-y)*(item.y()-y)));
        return result;
    }
}
