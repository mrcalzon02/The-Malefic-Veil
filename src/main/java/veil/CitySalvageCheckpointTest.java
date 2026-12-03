package veil;

import hbnet.Hbnet;
import hbnet.Setup;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** A paid city salvage grant and its depletion must share the cold checkpoint. */
public final class CitySalvageCheckpointTest {
    private static final long SEED=20261042L;
    private static final int DUMPSTER=30;
    private static final CharacterRoster.Faction FACTION=CharacterRoster.Faction.THE_UNRAVELED;
    private static final Map<String,Integer> ACQUIRED=Map.of("FIBER",3);

    private static void require(boolean condition,String detail){
        if(!condition)throw new AssertionError(detail);
    }

    private static void await(NetLink actor,BooleanSupplier condition,String detail)
            throws InterruptedException{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while(System.nanoTime()<deadline){
            require(actor.connected(),"Disconnected during "+detail);
            actor.npcs.clear();
            if(condition.getAsBoolean())return;
            Thread.sleep(10);
        }
        throw new AssertionError("Timed out during "+detail);
    }

    private static boolean at(NetLink actor,double x,double y){
        var pose=actor.self();
        return pose!=null&&!pose.dead()&&pose.level()==0&&pose.stair()==-1
            &&Math.abs(pose.x()-x)<.00001&&Math.abs(pose.y()-y)<.00001;
    }

    private static void walk(NetLink actor,double x,double y)throws InterruptedException{
        var from=actor.self();
        double dx=x-from.x(),dy=y-from.y();
        double heading=Math.atan2(dy,dx);
        int steps=(int)Math.ceil(Math.hypot(dx,dy)/.25);
        for(int step=1;step<=steps;step++){
            double nextX=from.x()+dx*step/steps,nextY=from.y()+dy*step/steps;
            Thread.sleep(60);
            actor.state(nextX,nextY,heading,2);
            await(actor,()->at(actor,nextX,nextY),"host walking receipt");
        }
    }

    private static String scavenge(NetLink actor)throws InterruptedException{
        actor.scavenge(DUMPSTER);
        await(actor,()->!actor.itemResults.isEmpty(),"city salvage result");
        return actor.itemResults.remove();
    }

    private static LanServer host(Path world,Hbnet.Server transport)throws Exception{
        return new LanServer(0,SEED,world,false,HostAiSettings.defaults(),transport);
    }

    private static void checkColdCheckpoint(Path world,Hbnet.Server transport,Hbnet.Client credentials,
                                            String account)throws Exception{
        try(var host=host(world,transport);var actor=new NetLink("127.0.0.1",host.port(),credentials)){
            await(actor,()->account.equals(actor.accountKey())&&actor.cityFloors()&&at(actor,1.5,1.5)
                &&actor.salvageNodes.containsKey(DUMPSTER),"authenticated new city spawn and salvage catalog");
            require(actor.survivalInventory.isEmpty(),"Fresh account unexpectedly carries materials");
            actor.selectFaction(FACTION);
            await(actor,()->FACTION.name().equals(actor.faction()),"faction enrollment");
            actor.sceneReady();
            for(var stop:new double[][]{{3,2.5},{3.5,3.5},{5.5,3.5},{7.5,2.5}})
                walk(actor,stop[0],stop[1]);
            require(scavenge(actor).equals("SCAVENGE_RESULT|30|OK"),"Fresh source was denied");
            await(actor,()->actor.survivalInventory.equals(ACQUIRED)&&actor.salvageNodes.get(DUMPSTER).depleted(),
                "first authoritative grant and depletion");
            require(scavenge(actor).equals("SCAVENGE_RESULT|30|DENIED"),"Same-session retry was granted");
            host.saveNow();
        }
        try(var host=host(world,transport);var actor=new NetLink("127.0.0.1",host.port(),credentials)){
            await(actor,()->account.equals(actor.accountKey())&&at(actor,7.5,2.5)
                &&actor.survivalInventory.equals(ACQUIRED)&&actor.salvageNodes.containsKey(DUMPSTER),
                "cold restored account and salvage catalog");
            actor.sceneReady();
            require(actor.salvageNodes.get(DUMPSTER).depleted(),"Cold restart reopened the spent dumpster");
            require(scavenge(actor).equals("SCAVENGE_RESULT|30|DENIED"),"Cold restart allowed a second grant");
            require(actor.survivalInventory.equals(ACQUIRED),"Rejected scavenging changed carried materials");
        }
    }

    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory("veil-salvage-checkpoint-");
        try{
            Path keys=root.resolve("tls");
            var transport=Setup.initialize(keys,null);
            var identity=Hbnet.Identity.create();
            char[] secret=Files.readString(keys.resolve("room.secret")).toCharArray();
            var credentials=new Hbnet.Client(transport.fingerprint,"malefic-veil",identity,secret);
            Arrays.fill(secret,'\0');
            try{
                checkColdCheckpoint(root.resolve("world"),transport,credentials,"acct_"+identity.id());
            }finally{credentials.clear();}
        }finally{
            try(var paths=Files.walk(root)){
                for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);
            }
        }
        System.out.println("PASS CITY_SALVAGE_CHECKPOINT real walk, paid grant, and exact cold depletion");
    }
}
