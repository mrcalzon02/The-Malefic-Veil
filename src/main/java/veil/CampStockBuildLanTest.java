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

/** A paid build emits the live crate debit over the authenticated gameplay connection. */
public final class CampStockBuildLanTest {
    private static final long SEED=20261042L;
    private static final CharacterRoster.Faction FACTION=CharacterRoster.Faction.THE_UNRAVELED;
    private static final Map<String,Integer> FUNDED=Map.of("TIMBER",14,"FIELD_STONE",12,"FIBER",7);
    private static final Map<String,Integer> REMAINING=Map.of("TIMBER",2,"FIBER",1);

    private static void check(boolean condition,String detail){
        if(!condition)throw new AssertionError(detail);
    }

    private static void await(NetLink actor,BooleanSupplier condition,String detail)
            throws InterruptedException{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while(System.nanoTime()<deadline){
            check(actor.connected(),"Disconnected during "+detail);
            actor.npcs.clear();
            if(condition.getAsBoolean())return;
            Thread.sleep(10);
        }
        throw new AssertionError("Timed out during "+detail);
    }

    private static void fixture(Path world,String account)throws Exception{
        var match=new ArenaSystems(SEED);
        var actor=match.join(1);
        check(match.assignAccount(1,account)&&match.enrollFaction(1,FACTION),"Fixture owner");
        actor.x=-5;
        actor.y=-51;
        actor.angle=Math.PI;
        actor.resetWalkingPose();
        var camp=new World.Device(-3,-51.9,ArenaSystems.CAMP_STAKE);
        var crate=new World.Device(-3.9,-53,ArenaSystems.STORAGE_CRATE);
        camp.ownerKey=crate.ownerKey=account;
        match.world.devices.add(camp);
        match.world.devices.add(crate);
        for(var part:FUNDED.entrySet()){
            check(crate.storage.delivered(SurvivalCrafting.Item.valueOf(part.getKey()),part.getValue()),
                "Fixture paid stock");
        }
        check(actor.survival.acquire(SurvivalCrafting.Item.EDIBLES,1,false),"Carried inventory sentinel");
        check(match.reviewBuild(1,ArenaSystems.CLAIM_HEART).allowed(),"Fixture claim site is obstructed");
        HostCheckpoint.save(match,world);
    }

    private static LanServer host(Path world,Hbnet.Server transport)throws Exception{
        return new LanServer(0,SEED,world,false,HostAiSettings.defaults(),transport);
    }

    private static boolean hasClaim(NetLink actor){
        return actor.structures.stream().anyMatch(d->d.kind()==ArenaSystems.CLAIM_HEART&&d.hp()>0);
    }

    private static void test(Path world,Hbnet.Server transport,Hbnet.Client credentials,String account)
            throws Exception{
        try(var host=host(world,transport);var actor=new NetLink("127.0.0.1",host.port(),credentials)){
            await(actor,()->account.equals(actor.accountKey())&&actor.cityFloors()&&actor.campStock.equals(FUNDED)
                &&actor.survivalInventory.equals(Map.of("EDIBLES",1)),"authenticated owner and funded nearby crate");
            actor.sceneReady();
            actor.build(ArenaSystems.CLAIM_HEART);
            await(actor,()->!actor.buildResults.isEmpty()&&hasClaim(actor),"accepted claim and live device");
            var result=actor.buildResults.remove();
            check(result.kind()==ArenaSystems.CLAIM_HEART&&result.reason().equals("OK"),"Claim was not accepted");
            actor.ping();
            await(actor,()->actor.roundTripMs()>=0,"post-build receipt barrier");
            check(actor.campStock.equals(REMAINING),
                "Successful claim left stale crate stock over LAN: "+actor.campStock);
            check(actor.survivalInventory.equals(Map.of("EDIBLES",1)),"Construction altered carried stock");
            host.saveNow();
        }
        try(var host=host(world,transport);var actor=new NetLink("127.0.0.1",host.port(),credentials)){
            await(actor,()->account.equals(actor.accountKey())&&hasClaim(actor)
                &&actor.campStock.equals(REMAINING)&&actor.survivalInventory.equals(Map.of("EDIBLES",1)),
                "cold restored exact crate, claim, and carried stock");
        }
    }

    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory("veil-camp-build-stock-");
        try{
            Path keys=root.resolve("tls");
            var transport=Setup.initialize(keys,null);
            var identity=Hbnet.Identity.create();
            char[] secret=Files.readString(keys.resolve("room.secret")).toCharArray();
            var credentials=new Hbnet.Client(transport.fingerprint,"malefic-veil",identity,secret);
            Arrays.fill(secret,'\0');
            try{
                String account="acct_"+identity.id();
                Path world=root.resolve("world");
                fixture(world,account);
                test(world,transport,credentials,account);
            }finally{credentials.clear();}
        }finally{
            try(var paths=Files.walk(root)){
                for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);
            }
        }
        System.out.println("PASS CAMP_STOCK_BUILD_LAN exact paid claim debit over the wire and after cold restart");
    }
}
