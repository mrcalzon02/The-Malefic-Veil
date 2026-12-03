package veil;

import java.util.*;

/**
 * Authoritative bulk cargo from fixed RESOURCE city plots. On-foot loading
 * onto a stationary truck; no backpack teleportation of multi-pallet stock.
 * METAL_STOCK and MACHINE_PARTS are distinct crafting resources. Source-kit
 * ground art is pallet/pallet-small; the two truck-cargo meshes show loads.
 */
public final class CargoHaulage {
    public record Site(int id,int x,int y,String plot,String resource,int stock,
                       long refillAt,String groundMesh) {}
    public record Drop(int id,double x,double y,String resource,long createdAt) {}
    public record YardSave(int id,int stock,long refillAt) {}
    public record TruckSave(int id,String cargo) {}
    public record Snapshot(long clock,int nextDrop,List<YardSave> yards,
                           List<TruckSave> trucks,List<Drop> drops) {}
    private static final class Yard {
        int id,x,y,stock=1;
        long refillAt;
        String plot,resource;
        boolean needsOpenTruckAccess;
    }
    private final World world;
    private final Vehicles vehicles;
    private final List<Yard> yards=new ArrayList<>();
    private final List<Drop> drops=new ArrayList<>();
    private long clock;
    private int nextDrop=1;
    public static final long REFILL_MS=180_000L;
    public static final long DROP_LIFETIME_MS=1_800_000L;
    public static final int DROP_CAP=128;
    public static final int CARGO_DAMAGE_THRESHOLD=80;
    public static final int LAYDOWN_CAPACITY=3;
    static final double MAX_STORAGE_DISTANCE=6;
    public CargoHaulage(World world,Vehicles vehicles){
        this.world=Objects.requireNonNull(world);
        this.vehicles=Objects.requireNonNull(vehicles);
        for(CityLayout.Plot plot:world.city.plots()){
            if(plot.template().category()!=CityLayout.Category.RESOURCE||yards.size()>=24)continue;
            int x0=plot.x()*CityLayout.CELL,y0=plot.y()*CityLayout.CELL;
            int x1=plot.right()*CityLayout.CELL,y1=plot.bottom()*CityLayout.CELL;
            List<int[]> frontage=new ArrayList<>();
            // Find potential yard positions within loading range of a street.
            for(int x=x0+1;x<x1-1;x++)for(int y=y0+1;y<y1-1;y++){
                if(!world.canWalk(x+.5,y+.5))continue;
                boolean adjacent=false;
                for(int dx=-4;dx<=4&&!adjacent;dx++)
                    for(int dy=-4;dy<=4&&!adjacent;dy++){
                        int ax=x+dx,ay=y+dy;
                        if(ax<1||ay<1||ax>=World.SIZE-1||ay>=World.SIZE-1)continue;
                        if(!world.city.road(ax/CityLayout.CELL,ay/CityLayout.CELL))continue;
                        if(world.canWalk(ax+.5,ay+.5)&&Math.hypot(dx,dy)<=4)adjacent=true;
                    }
                if(adjacent)frontage.add(new int[]{x,y});
            }
            if(frontage.isEmpty())continue;
            long salt=World.mix(world.seed^((long)plot.x()<<32)^plot.y()*1000003L);
            int[] at=frontage.get((int)Math.floorMod(salt,frontage.size()));
            boolean metal=(salt&1)==0;
            Yard yard=new Yard();yard.id=yards.size();
            yard.x=at[0];yard.y=at[1];
            yard.plot=plot.template().id();
            yard.resource=metal?"METAL_STOCK":"MACHINE_PARTS";
            if (isReferenceFreightTerminal(plot)) useEastLoadingDoor(plot, yard);
            yards.add(yard);
        }
        if(yards.size()<4)throw new IllegalStateException("Insufficient roadside cargo yards");
        // Both resource types must be obtainable; do not let seed bias erase one.
        yards.get(0).resource="METAL_STOCK";
        yards.get(1).resource="MACHINE_PARTS";
        // Ground stacks are dynamically rendered by the client from live yard
        // stock. They must DISAPPEAR when loaded, not persist as static props.
    }

    private boolean isReferenceFreightTerminal(CityLayout.Plot plot) {
        return world.seed == 20261020L && world.city.version() == CityLayout.Version.FRONTAGE
            && plot.x() == 18 && plot.y() == 4 && plot.template().id().equals("2x2_resource_freight-terminal");
    }

    private void useEastLoadingDoor(CityLayout.Plot plot, Yard yard) {
        var door = world.city.entrances(plot).stream()
            .filter(entry -> entry.roadFacing() && entry.side() == CityLayout.Side.EAST)
            .findFirst().orElseThrow(() -> new IllegalStateException("Freight terminal has no east loading door"));
        int loadingX = (int)Math.floor(door.x() - 1.5), loadingZ = (int)Math.floor(door.y());
        double roadX = door.x() + 1.5;
        if (!world.city.road((int)roadX / CityLayout.CELL, loadingZ / CityLayout.CELL)
                || !world.canWalk(loadingX + .5, loadingZ + .5)
                || !world.canWalk(roadX, door.y())
                || !world.lineClear(loadingX + .5, loadingZ + .5, roadX, door.y()))
            throw new IllegalStateException("Freight terminal east loading lane is obstructed");
        // Keep the generated ID and resource, which are already referenced by saved loads.
        yard.x = loadingX;
        yard.y = loadingZ;
        yard.needsOpenTruckAccess = true;
    }

    private static String groundMesh(String type){
        return "METAL_STOCK".equals(type)?"pallet":"pallet-small";
    }
    public synchronized List<Site> sites(){
        List<Site> out=new ArrayList<>();
        for(Yard yard:yards)out.add(new Site(yard.id,yard.x,yard.y,
            yard.plot,yard.resource,yard.stock,yard.refillAt,groundMesh(yard.resource)));
        return List.copyOf(out);
    }
    public synchronized List<Drop> drops(){return List.copyOf(drops);}
    /** Only the host accepts loading; on foot near both bay and parked truck. */
    public synchronized boolean load(int playerId,double px,double py,int carId,int siteId){
        if(siteId<0||siteId>=yards.size()||!Double.isFinite(px)||!Double.isFinite(py))
            return false;
        Yard yard=yards.get(siteId);
        Vehicles.State car=vehicles.state(carId);
        if(car==null||yard.stock==0||Math.hypot(px-yard.x-.5,py-yard.y-.5)>2.5||
            Math.hypot(car.x()-yard.x-.5,car.y()-yard.y-.5)>4.2||
            Math.hypot(px-car.x(),py-car.y())>4.5||
            vehicles.carDrivenBy(playerId)>=0||Math.abs(car.speed())>.10)return false;
        if(!world.lineClear(px,py,yard.x+.5,yard.y+.5))return false;
        if (yard.needsOpenTruckAccess && (!world.lineClear(yard.x + .5, yard.y + .5, car.x(), car.y())
                || !world.lineClear(px, py, car.x(), car.y()))) return false;
        if(!vehicles.loadCargo(carId,yard.resource))return false;
        yard.stock--;yard.refillAt=clock+REFILL_MS;
        return true;
    }
    /** Recover a dropped load by hand-transfer directly to a nearby intact truck. */
    public synchronized boolean recover(int playerId,double px,double py,int carId,int dropId){
        Vehicles.State car=vehicles.state(carId);
        if(car==null||vehicles.carDrivenBy(playerId)>=0||Math.abs(car.speed())>.10)return false;
        for(int i=0;i<drops.size();i++){
            Drop d=drops.get(i);
            if(d.id()!=dropId)continue;
            if(Math.hypot(px-d.x(),py-d.y())>2.5||
                Math.hypot(car.x()-d.x(),car.y()-d.y())>4.2||
                !world.lineClear(px,py,d.x(),d.y()))return false;
            if(!vehicles.loadCargo(carId,d.resource()))return false;
            drops.remove(i);return true;
        }
        return false;
    }
    /** Move one legitimate parked truck load into a physically carried
     * staging inventory at an owned wilderness camp. The permanent
     * settlement warehouse remains a separate future system. */
    public synchronized boolean unload(int playerId,double px,double py,int carId,
                                         double campX,double campY,SurvivalCrafting bag){
        Vehicles.State car=vehicles.state(carId);
        Vehicles.Load load=vehicles.cargo(carId);
        if(bag==null||car==null||load==null||load.resourceType()==null||
           !Double.isFinite(px)||!Double.isFinite(py)||
           world.detailedCity(campX,campY)||world.detailedCity(car.x(),car.y())||
           car.hp()<=CARGO_DAMAGE_THRESHOLD||car.driverId()>=0||
           vehicles.carDrivenBy(playerId)>=0||Math.abs(car.speed())>.10||
           Math.hypot(px-campX,py-campY)>3.0||
           Math.hypot(car.x()-campX,car.y()-campY)>4.2||
           Math.hypot(px-car.x(),py-car.y())>4.5||
           !world.lineClear(px,py,campX,campY)||
           !world.lineClear(px,py,car.x(),car.y()))return false;
        SurvivalCrafting.Item item=SurvivalCrafting.Item.valueOf(load.resourceType());
        if(!bag.canAcquire(item,1,true))return false;
        String released=vehicles.takeCargo(carId);
        if(!load.resourceType().equals(released))
            throw new IllegalStateException("Truck load changed after verified preflight");
        if(!bag.acquire(item,1,true))
            throw new IllegalStateException("Cargo capacity changed after verified preflight");
        return true;
    }
    /** Host-authorized unloading from parked truck into fixed wilderness crate. */
    public synchronized boolean unloadToStorage(int id,double px,double py,int carId,
                     double campX,double campY,double crateX,double crateY,
                     CampStockpile storage){
        if(world.detailedCity(campX,campY)||Math.hypot(crateX-campX,crateY-campY)>MAX_STORAGE_DISTANCE)return false;
        return unloadToStorage(id,px,py,carId,crateX,crateY,storage);
    }
    private boolean canUnloadAt(int id,double px,double py,int carId,double x,double y){
        Vehicles.State car=vehicles.state(carId);
        Vehicles.Load load=vehicles.cargo(carId);
        return car!=null&&load!=null&&load.resourceType()!=null&&
            Double.isFinite(px)&&Double.isFinite(py)&&Double.isFinite(x)&&Double.isFinite(y)&&
            !world.detailedCity(car.x(),car.y())&&!world.detailedCity(x,y)&&
            car.hp()>CARGO_DAMAGE_THRESHOLD&&car.driverId()<0&&
            vehicles.carDrivenBy(id)<0&&Math.abs(car.speed())<=.10&&
            Math.hypot(px-x,py-y)<=3&&Math.hypot(car.x()-x,car.y()-y)<=4.2&&world.lineClear(px,py,x,y)&&
            world.lineClear(px,py,car.x(),car.y());
    }
    synchronized boolean canUnloadAtReceiver(int id,double px,double py,int carId,double x,double y){
        if(!canUnloadAt(id,px,py,carId,x,y))return false;
        Vehicles.State car=vehicles.state(carId);
        return Math.hypot(px-car.x(),py-car.y())<=4.5;
    }
    synchronized boolean unloadToStorage(int id,double px,double py,int carId,
                                          double x,double y,CampStockpile storage){
        if(storage==null||!canUnloadAt(id,px,py,carId,x,y))return false;
        Vehicles.Load load=vehicles.cargo(carId);
        SurvivalCrafting.Item kind=SurvivalCrafting.Item.valueOf(load.resourceType());
        if(!storage.canAdd(kind,1))return false;
        String removed=vehicles.takeCargo(carId);
        if(!load.resourceType().equals(removed))
            throw new IllegalStateException("Truck cargo changed before transfer");
        if(!storage.delivered(kind,1))
            throw new IllegalStateException("Receiving stock changed before transfer");
        return true;
    }
    static boolean validLaydownStock(Map<SurvivalCrafting.Item,Integer> stock){
        return CampStockpile.valid(stock)&&stock.keySet().stream().allMatch(CargoHaulage::laydownFreight)&&
            stock.values().stream().mapToInt(Integer::intValue).sum()<=LAYDOWN_CAPACITY;
    }
    static boolean laydownFreight(SurvivalCrafting.Item item){
        return item==SurvivalCrafting.Item.METAL_STOCK||item==SurvivalCrafting.Item.MACHINE_PARTS;
    }
    /** Damage checks always take the truck's load only once. */
    public synchronized void advance(long ms){
        if(ms<0||ms>1000)throw new IllegalArgumentException("Bad cargo world tick");
        clock+=ms;
        // Wreckage cannot be an unbounded denial-of-service vector on public
        // hosts. Recoverable loads remain for 30 in-game minutes; expiry is
        // based on persisted world time, with deterministic oldest-first order.
        drops.removeIf(drop->clock-drop.createdAt()>=DROP_LIFETIME_MS);
        for(Yard yard:yards)if(yard.stock==0&&clock>=yard.refillAt)
            yard.stock=1;
        for(Vehicles.State vehicle:vehicles.states()){
            Vehicles.Load load=vehicles.cargo(vehicle.id());
            if(load==null||load.resourceType()==null||vehicle.hp()>CARGO_DAMAGE_THRESHOLD)continue;
            String resource=vehicles.ejectCargo(vehicle.id());
            if(resource!=null){
                if(drops.size()>=DROP_CAP)drops.remove(0);
                drops.add(new Drop(nextDrop++,vehicle.x(),vehicle.y(),resource,clock));
            }
        }
    }
    public synchronized Snapshot snapshot(){
        List<YardSave> ys=new ArrayList<>();
        for(Yard y:yards)ys.add(new YardSave(y.id,y.stock,y.refillAt));
        List<TruckSave> cs=new ArrayList<>();
        for(Vehicles.State car:vehicles.states()){
            Vehicles.Load load=vehicles.cargo(car.id());
            cs.add(new TruckSave(car.id(),load==null?null:load.resourceType()));
        }
        return new Snapshot(clock,nextDrop,List.copyOf(ys),List.copyOf(cs),List.copyOf(drops));
    }
    /** Load must be applied only after corresponding validated car restoration. */
    public synchronized void restore(Snapshot snap){
        if(snap==null||snap.clock<0||snap.nextDrop<1||snap.yards.size()!=yards.size()||
            snap.trucks.size()!=vehicles.states().size()||snap.drops.size()>DROP_CAP)
            throw new IllegalArgumentException("Corrupt cargo snapshot");
        Set<Integer> ids=new HashSet<>();
        int highest=0;
        for(int i=0;i<yards.size();i++){
            YardSave save=snap.yards.get(i);
            if(save.id()!=i||(save.stock()!=0&&save.stock()!=1)||
                save.refillAt()<0||save.refillAt()>Long.MAX_VALUE-REFILL_MS)
                throw new IllegalArgumentException("Corrupt cargo yard");
        }
        for(int i=0;i<snap.trucks.size();i++){
            TruckSave save=snap.trucks.get(i);
            Vehicles.State vehicle=vehicles.state(i);
            if(save.id()!=i||vehicle==null||!validType(save.cargo())||
                save.cargo()!=null&&vehicle.hp()<=CARGO_DAMAGE_THRESHOLD)
                throw new IllegalArgumentException("Corrupt truck load");
        }
        for(Drop drop:snap.drops){
            if(drop.id()<1||!ids.add(drop.id())||
                !Double.isFinite(drop.x())||!Double.isFinite(drop.y())||
                drop.x()<0||drop.y()<0||drop.x()>=World.SIZE||drop.y()>=World.SIZE||
                !validType(drop.resource())||drop.resource()==null||
                drop.createdAt()<0||drop.createdAt()>snap.clock)
                throw new IllegalArgumentException("Corrupt dropped cargo");
            highest=Math.max(highest,drop.id());
        }
        if(highest>=snap.nextDrop)throw new IllegalArgumentException("Drop IDs cannot rewind");
        for(int i=0;i<yards.size();i++){
            Yard y=yards.get(i);
            YardSave saved=snap.yards.get(i);
            y.stock=saved.stock();y.refillAt=saved.refillAt();
        }
        for(TruckSave load:snap.trucks)
            if(!vehicles.restoreCargo(load.id(),load.cargo()))
                throw new IllegalArgumentException("Cannot restore valid truck cargo");
        drops.clear();drops.addAll(snap.drops);
        clock=snap.clock;nextDrop=snap.nextDrop;
    }
    private static boolean validType(String type){
        return type==null||type.equals("METAL_STOCK")||type.equals("MACHINE_PARTS");
    }
    public synchronized long time(){return clock;}
}
