package veil;
import java.util.*;
import java.lang.reflect.*;
import java.nio.file.*;
import static veil.ArsenalCatalog.*;

/** Deterministic gameplay checks, including denials and actual damage rather than catalog counts. */
public final class ArsenalSystemsTest {
    static int checks;
    static void check(boolean ok,String why){checks++;if(!ok)throw new AssertionError(why);}
    @SuppressWarnings("unchecked") static ArsenalSystems.State state(ArenaSystems h)throws Exception{
        Field f=ArsenalSystems.class.getDeclaredField("active");f.setAccessible(true);return ((Map<Integer,ArsenalSystems.State>)f.get(h.arsenal)).get(1);
    }
    static ArenaSystems fixture(){ArenaSystems h=new ArenaSystems(20261020);h.world.npcs.clear();h.join(1);h.player(1).angle=0;return h;}
    static void tick(ArenaSystems h,long ms){while(ms>0){long d=Math.min(ms,100);h.advance(d);ms-=d;}}
    private static void pickUpMapWeapon(ArenaSystems game,int weapon){
        var actor=game.player(1);
        double x=actor.x,y=actor.y;
        for(int i=0;i<game.arsenal.loot.size();i++){
            var loot=game.arsenal.loot.get(i);
            if(loot.taken||loot.type!=0||loot.value!=weapon)continue;
            actor.x=loot.x;actor.y=loot.y;
            try{check(game.arsenal.pickup(1,i).ok(),"Map weapon acquired with its instance ID");}
            finally{actor.x=x;actor.y=y;}
            return;
        }
        throw new AssertionError("Missing fixture map weapon "+weapon);
    }

    /** Isolated firing-mode fixtures start with one staged gun and its carried identity. */
    private static void stageWeapon(ArenaSystems game,int weapon)throws Exception{
        var st=state(game);
        if((st.owned&(1L<<weapon))==0){
            st.owned|=1L<<weapon;
            st.weaponInstanceIds[weapon]=UUID.randomUUID().toString();
        }
        st.clip[weapon]=get(weapon).capacity();
        st.reserve[weapon]=get(weapon).capacity()*2;
        check(game.arsenal.ownedItemInstances(1).containsKey(weapon),"Firing fixture has a physical item ID");
        check(game.arsenal.select(1,weapon).ok(),"Firing fixture can equip "+get(weapon).name());
    }
    public static void main(String[] args)throws Exception{
        ArenaSystems h=fixture();
        Set<Integer> pool=new TreeSet<>();for(var l:h.arsenal.loot)if(l.type==0){pool.add(l.value);check(l.value<8,"advanced weapon leaked to map");}
        check(pool.size()==8,"all eight basic weapons present");
        check(!h.arsenal.select(1,9).ok(),"unowned weapon selection");
        check(!h.arsenal.craft(1,9).ok(),"craft without bench");
        var s=state(h);s.clip[0]=1;int ammo=s.reserve[0];
        check(h.arsenal.reload(1).ok(),"reload starts");check(s.clip[0]==1&&s.reserve[0]==ammo,"reload not instantaneous");
        check(!h.arsenal.fire(1,false,1).fired(),"fire during reload");tick(h,1500);check(s.clip[0]==get(0).capacity(),"reload completes");
        pickUpMapWeapon(h,1);
        s.clip[0]=0;
        check(h.arsenal.reload(1).ok()&&h.arsenal.select(1,1).ok(),"switch an in-progress reload to a real gun");
        tick(h,1600);
        check(s.clip[0]==0,"switch cancels reload without minting ammo");
        // Each primary and secondary traverses real host firing rules; projectile modes advance.
        for(int w=0;w<32;w++)for(boolean alt:new boolean[]{false,true}){
            ArenaSystems a=fixture();
            stageWeapon(a,w);
            a.world.npcs.add(new World.Npc(4,1.5));
            if(alt&&(w==16||w==25)){a.world.npcs.clear();a.arsenal.fire(1,false,1);tick(a,100);}
            long seq=10;var shot=a.arsenal.fire(1,alt,seq++);if(shot.reason().equals("CHARGING")){tick(a,mode(w,alt).charge()+100);shot=a.arsenal.fire(1,alt,seq++);}
            check(shot.fired(),get(w).name()+" mode "+alt+" failed: "+shot.reason());
            check(!a.arsenal.fire(1,alt,seq-1).fired(),"duplicate replay");
            // Measure projectile expiry without clearing the collection through death.
            a.player(1).protectedUntil=a.time()+6000;
            tick(a,5000);
            check(!a.player(1).dead,"Projectile timeout was exercised with a living shooter");
            check(a.arsenal.effects().stream().noneMatch(e->e.kind().equals("PROJECTILE")),"finite projectile lifetime");
            if(!alt&&w<3)check(a.world.npcs.get(0).hp<80,"real ballistic hit "+w);
        }
        ArenaSystems chain=fixture();
        stageWeapon(chain,14);
        chain.player(1).angle=Math.PI/2;chain.world.npcs.add(new World.Npc(1.5,4));chain.world.npcs.add(new World.Npc(1.5,5));chain.world.npcs.add(new World.Npc(1.5,6));
        check(chain.arsenal.fire(1,false,1).fired(),"chain fired");check(chain.world.npcs.stream().allMatch(n->n.hp<80),"lightning hits distinct nearby enemies");
        verifyProjectileDeath();
        verifyFabrication();
        System.out.println("PASS ArsenalSystemsTest: "+checks+" assertions, 64 firing modes, timed reloads, splash-death cleanup and exact identity persistence");
    }
    private static void verifyProjectileDeath()throws Exception{
        ArenaSystems game=fixture();
        String account="acct_"+"b".repeat(64);
        check(game.assignAccount(1,account),"authenticate the projectile death account");
        stageWeapon(game,23);
        var carried=game.arsenal.ownedItemInstances(1);
        check(game.arsenal.fire(1,true,1).fired(),"deploy Cathedral smoke");
        tick(game,2300);
        check(game.arsenal.effects().stream().anyMatch(effect->effect.kind().equals("SMOKE")),
            "shooter owns an active smoke field");
        World.Npc target=new World.Npc(3,1.5);
        target.kind="lost-stalker";
        game.world.npcs.add(target);
        check(game.arsenal.fire(1,false,2).reason().equals("CHARGING"),"charge Cathedral mortar");
        tick(game,800);
        check(game.arsenal.fire(1,false,3).fired(),"launch Cathedral mortar");
        tick(game,500);
        check(game.player(1).dead&&game.arsenal.ownedItemInstances(1).isEmpty(),
            "self-splash death removed carried guns");
        var audit=game.lastDeathLoss(account);
        check(audit!=null&&audit.lostWeaponInstances().equals(carried),
            "self-splash death recorded the exact lost weapon IDs");
        check(game.arsenal.effects().stream().noneMatch(effect->
            effect.kind().equals("PROJECTILE")||effect.kind().equals("SMOKE")),
            "death removed the projectile and existing smoke before the tick returned");
    }

    private static void verifyFabrication()throws Exception{
        ArenaSystems game=new ArenaSystems(20261020);
        game.join(1);
        var actor=game.player(1);
        String key="acct_"+"a".repeat(64);
        check(game.assignAccount(1,key),"authenticate the fabrication account");
        double bx=Double.NaN,by=Double.NaN;
        search:for(int x=-144;x<=264;x+=5)for(int y=-144;y<=264;y+=5){
            if(!game.world.detailedCity(x+.5,y+.5)&&game.world.canWalk(x+.5,y+.5)
                &&!game.world.worldStructureAt(x+.5,y+.5,.55)){
                bx=x+.5;by=y+.5;
                break search;
            }
        }
        check(Double.isFinite(bx),"valid wilderness craft bench fixture site");
        actor.x=bx;actor.y=by;
        World.Device bench=new World.Device(bx,by,ArenaSystems.FIELD_BENCH);
        bench.ownerId=1;bench.ownerKey=key;
        game.world.devices.add(bench);
        check(game.arsenal.craft(1,9).reason().equals("FACTION_RECIPE"),"unaligned fabrication denied");
        check(game.enrollFaction(1,CharacterRoster.Faction.THE_PENITENT)
            &&game.arsenal.faction(1,1).ok(),"host faction enrollment is separate from class");
        var inventory=state(game);
        int scrap=actor.scrap;
        check(!game.arsenal.craft(1,9).ok()&&actor.scrap==scrap,"resource failure atomic");
        actor.scrap=500;
        Arrays.fill(inventory.materials,200);
        check(game.arsenal.craft(1,9).ok(),"tier-one energy recipe");
        check(!game.arsenal.faction(1,2).ok(),"existing account affiliation cannot switch");
        check(!game.arsenal.craft(1,12).ok(),"higher bench tier denied");
        check(game.arsenal.upgrade(1).ok(),"bench tier two upgrade");
        check(game.arsenal.craft(1,12).ok(),"research prerequisite and tier two");
        long mask=inventory.owned;
        int afterCraft=actor.scrap;
        check(!game.arsenal.craft(1,12).ok()&&inventory.owned==mask&&actor.scrap==afterCraft,
            "duplicate craft does not debit");
        bench.hp=0;
        check(!game.arsenal.craft(1,32).ok(),"destroyed bench unavailable");
        bench.hp=100;
        var instanceIds=game.arsenal.ownedItemInstances(1);
        check(instanceIds.keySet().equals(Set.of(0,9,12))&&Set.copyOf(instanceIds.values()).size()==3,
            "real fabrication gave every owned gun a separate identity");
        Path dir=Files.createTempDirectory("veil-arsenal-");
        try{
            HostCheckpoint.save(game,dir);
            ArenaSystems restored=new ArenaSystems(20261020);
            check(HostCheckpoint.load(restored,dir),"paired account and inventory snapshots load");
            restored.join(1);
            check(restored.assignAccount(1,key),"rejoin the original fabrication account");
            var view=restored.arsenal.view(1);
            check(view.owned()==mask&&view.faction()==1&&view.factionLocked(),
                "crafted ownership and host faction survive restart");
            check(view.materials()[1]==inventory.materials[1],"materials survive restart");
            check(restored.arsenal.ownedItemInstances(1).equals(instanceIds),
                "persisted ownership retains the original gun IDs");
        }finally{
            try(var files=Files.walk(dir)){
                for(Path path:files.sorted(Comparator.reverseOrder()).toList())Files.delete(path);
            }
        }
    }

    static Mode mode(int w,boolean a){return a?get(w).alternate():get(w).primary();}
}
