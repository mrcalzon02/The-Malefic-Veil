package veil;

import java.util.*;

/**
 * Server-owned city scavenging and temporary item handoffs. This service never
 * accepts a client-supplied item yield, trade inventory, or pickup position.
 * The host must provide authoritative character positions and inventories.
 */
public final class CityLootEconomy {
    public static final long GROUND_LIFETIME_MS=20L*60_000L;
    public enum Source {
        DUMPSTER, TRUCK, MARKET_STOCK, PHARMACY_STOCK, WORKSHOP_SALVAGE, DEPOT_STOCK
    }
    public record Container(int id,Source source,double x,double y,
                            SurvivalCrafting.Item item,int quantity) {}
    public record GroundItem(long id,double x,double y,SurvivalCrafting.Item item,
                             int quantity,long expiresAtMs) {}
    private record Site(Container container,String sourceKey) {}
    private final World world;
    private final Map<Integer,Site> sites=new LinkedHashMap<>();
    private final Set<String> looted=new HashSet<>();
    private final Map<Long,GroundItem> ground=new LinkedHashMap<>();
    private long nextDropId=1;

    public CityLootEconomy(World world){
        this.world=Objects.requireNonNull(world);
        int index=0;
        for(World.UrbanProp prop:world.urbanProps){
            Source source = CitySiteSalvage.source(world.city, prop);
            if (source == null) continue;
            long roll = World.mix(world.seed ^ ((long) index * 0x9e3779b97f4a7c15L) ^
                Double.doubleToLongBits(prop.x()) ^
                Long.rotateLeft(Double.doubleToLongBits(prop.y()), 17));
            CitySiteSalvage.Reward reward = CitySiteSalvage.reward(source, roll);
            var container=new Container(index,source,prop.x(),prop.y(),reward.item(),reward.quantity());
            // The session ID can shift with catalog order. The physical source can persist.
            String key=prop.model()+":"+HexFormat.of().toHexDigits(Double.doubleToLongBits(prop.x()))+
                ":"+HexFormat.of().toHexDigits(Double.doubleToLongBits(prop.y()));
            sites.put(index,new Site(container,key));
            index++;
        }
    }
    public synchronized List<Container> containers(){
        return sites.values().stream().map(Site::container).toList();
    }
    public synchronized boolean looted(int id){
        Site site=sites.get(id);
        return site!=null&&looted.contains(site.sourceKey());
    }
    synchronized Set<String> depletedSources(){return Set.copyOf(looted);}
    synchronized void restoreDepletedSources(Set<String> sources){
        looted.clear();
        looted.addAll(sources);
    }
    static boolean validSourceKey(String key){
        return key.matches("[a-z0-9_-]{1,80}:[0-9a-f]{16}:[0-9a-f]{16}");
    }
    /** Container is depleted only after the carried-inventory commit succeeds. */
    public synchronized boolean scavenge(int id,double x,double y,SurvivalCrafting bag){
        Site site=sites.get(id);
        if(site==null||looted.contains(site.sourceKey())||bag==null)return false;
        Container c=site.container();
        if(!near(x,y,c.x(),c.y(),3)||
            !world.lineClear(x,y,c.x(),c.y())||
            !bag.acquire(c.item(),c.quantity(),false))return false;
        looted.add(site.sourceKey());
        return true;
    }
    private static boolean near(double ax,double ay,double bx,double by,double range){
        return Double.isFinite(ax)&&Double.isFinite(ay)&&
            Double.isFinite(bx)&&Double.isFinite(by)&&
            Math.hypot(ax-bx,ay-by)<=range;
    }
    /** Ground items expire in real elapsed host time even with no players nearby. */
    public synchronized void expire(long nowMs){
        ground.values().removeIf(g->nowMs>=g.expiresAtMs());
    }
    public synchronized List<GroundItem> ground(long nowMs){
        expire(nowMs);return List.copyOf(ground.values());
    }
    public synchronized boolean drop(SurvivalCrafting bag,SurvivalCrafting.Item item,
                int amount,double x,double y,long nowMs){
        expire(nowMs);
        if(bag==null||item==null||amount<1||amount>1000||
            !Double.isFinite(x)||!Double.isFinite(y)||nowMs<0||
            ground.size()>=1024||!world.canWalk(x,y)||!bag.debit(item,amount))return false;
        long id=nextDropId++;
        ground.put(id,new GroundItem(id,x,y,item,amount,nowMs+GROUND_LIFETIME_MS));
        return true;
    }
    public synchronized boolean pickup(long id,SurvivalCrafting recipient,
                double x,double y,long nowMs){
        expire(nowMs);
        GroundItem g=ground.get(id);
        if(g==null||recipient==null||!near(x,y,g.x(),g.y(),2.5)||
            !world.lineClear(x,y,g.x(),g.y())||
            !recipient.acquire(g.item(),g.quantity(),false))return false;
        ground.remove(id);
        return true;
    }
    /** The calling host supplies actual player coordinates and facing. */
    public synchronized boolean trade(SurvivalCrafting giver,SurvivalCrafting receiver,
                SurvivalCrafting.Item item,int count,
                double gx,double gy,double facing,double rx,double ry){
        if(giver==null||receiver==null||giver==receiver||
            !Double.isFinite(facing)||!near(gx,gy,rx,ry,3)||
            !world.lineClear(gx,gy,rx,ry))return false;
        double dx=rx-gx,dy=ry-gy;
        if(dx*Math.cos(facing)+dy*Math.sin(facing)<
            Math.hypot(dx,dy)*Math.cos(Math.PI/6))return false;
        return giver.transferTo(receiver,item,count);
    }
}
