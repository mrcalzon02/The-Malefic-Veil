package veil;
import java.util.function.BooleanSupplier;

/** Real sockets: weapon collection/selection/fire, inventory, effects, bench and specialist crafting. */
public final class ArsenalNetworkTest {
    static void until(BooleanSupplier condition,String why)throws Exception{long end=System.nanoTime()+5_000_000_000L;while(System.nanoTime()<end){if(condition.getAsBoolean())return;Thread.sleep(20);}throw new AssertionError(why);}
    public static void main(String[] args)throws Exception{
        try(LanServer server=new LanServer(0,20261020);
            NetLink a=new NetLink("127.0.0.1",server.port());
            NetLink b=new NetLink("localhost",server.port())){
            // Plain LAN identities are keyed by host and port. Each socket needs its own account.
            until(()->a.accountKey()!=null&&b.accountKey()!=null,"both client accounts authenticate");
            if(a.accountKey().equals(b.accountKey()))throw new AssertionError("Clients shared an account");
            var h=server.match;h.world.npcs.clear();until(()->a.arsenal()!=null,"inventory arrives");
            a.arsenalCraft(9);until(()->a.arsenalResults.contains("OWN_BENCH_REQUIRED"),"craft denied without a bench");
            int index=1;var drop=h.arsenal.loot.get(index);h.player(a.id).x=drop.x;h.player(a.id).y=drop.y;a.arsenalPickup(index);
            until(()->a.arsenal()!=null&&(a.arsenal().owned()&2)!=0,"weapon collected by host");until(()->b.arsenalPicked.contains(index),"weapon removed for other client");
            a.arsenalSelect(1);until(()->a.arsenal().selected()==1,"selection acknowledged");
            h.player(a.id).x=1.5;h.player(a.id).y=1.5;h.player(a.id).angle=0;h.player(b.id).x=4.0;h.player(b.id).y=1.5;
            // The socket handshake grants arrival protection. This shot tests post-arrival damage.
            synchronized(h){h.player(b.id).protectedUntil=0;}
            a.arsenalFire(false);until(()->h.player(b.id).hp<100,"new arsenal shot deals authoritative damage");until(()->b.self()!=null&&b.self().health()<100,"damage reaches victim");until(()->!b.arsenalEffects().isEmpty(),"firing effects replicated");
            a.fire(1);until(()->!a.shots.isEmpty(),"compatibility reply");if(a.shots.poll().fired())throw new AssertionError("Legacy command bypassed ownership");
            // Stage the kits, then exercise real camp placement and socket bench deployment.
            var p=h.player(a.id);
            p.cash=1000;
            p.scrap=500;
            if(!p.survival.acquire(SurvivalCrafting.Item.TENT_KIT,1,false)||
               !p.survival.acquire(SurvivalCrafting.Item.WORKBENCH,1,false))
                throw new AssertionError("Cannot stage camp and workbench kits");
            World.Device camp=null;
            synchronized(h){
                for(int x=-144;x<=264&&camp==null;x+=5)for(int y=-144;y<=264&&camp==null;y+=5){
                    if(h.world.detailedCity(x,y)||!h.world.canWalk(x,y))continue;
                    p.x=x;p.y=y;p.angle=0;
                    if(h.build(a.id,ArenaSystems.CAMP_STAKE))
                        camp=h.world.devices.get(h.world.devices.size()-1);
                }
                if(camp==null)throw new AssertionError("No valid wilderness camp site");
                boolean placed=false;
                for(double distance=1.4;distance<=3.8&&!placed;distance+=.4){
                    p.x=camp.x+distance;p.y=camp.y;p.angle=0;
                    placed=h.reviewBuild(a.id,ArenaSystems.FIELD_BENCH).allowed();
                }
                if(!placed)throw new AssertionError("No valid bench site near the camp");
            }
            a.build(ArenaSystems.FIELD_BENCH);
            until(()->h.world.devices.stream().anyMatch(d->d.kind==ArenaSystems.FIELD_BENCH),
                "bench built through socket");
            var state=ArsenalSystemsTest.state(h);state.materials[1]=100;state.materials[2]=100;state.materials[3]=100;
            a.selectFaction(CharacterRoster.Faction.THE_PENITENT);until(()->a.arsenal().faction()==1,"faction acknowledged");a.arsenalCraft(32);until(()->a.arsenal().materials()[4]>0,"frame component crafted");a.arsenalCraft(33);until(()->a.arsenal().materials()[5]>0,"power cell crafted");a.arsenalCraft(9);
            until(()->(a.arsenal().owned()&(1L<<9))!=0&&a.arsenal().factionLocked(),"specialist weapon fabricated and faction locked");a.arsenalSelect(9);until(()->a.arsenal().selected()==9,"crafted weapon equipped");
            a.arsenalSelect(31);Thread.sleep(150);if(a.arsenal().selected()!=9)throw new AssertionError("Unowned weapon selected");
            System.out.println("PASS ArsenalNetworkTest: two authenticated clients, real loot, ownership, damage, effects, bench, materials, faction and crafting");
        }
    }
}
