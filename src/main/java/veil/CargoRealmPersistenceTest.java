package veil;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Cargo and yard depletion survive a real checksummed save/restart, no material minting. */
public final class CargoRealmPersistenceTest {
    private static void check(boolean ok,String why){if(!ok)throw new AssertionError(why);}
    private static CargoHaulage.Site park(ArenaSystems game){
        game.join(10);
        ArenaSystems.Player p=game.player(10);
        for(var site:game.cargo.sites()){
            for(int dx=-4;dx<=4;dx++)for(int dy=-4;dy<=4;dy++){
                if(Math.hypot(dx,dy)>4||Math.hypot(dx,dy)<1.3)continue;
                double x=site.x()+.5+dx,y=site.y()+.5+dy;
                if(game.world.lineClear(site.x()+.5,site.y()+.5,x,y)&&
                    game.vehicles.restore(0,x,y,0,90,200)){
                    p.x=site.x()+.5;p.y=site.y()+.5;
                    return site;
                }
            }
        }
        throw new AssertionError("No valid resource depot and truck frontage");
    }

    private static int realmVersion(Path root)throws IOException{
        try(var file=new DataInputStream(Files.newInputStream(DurableRealm.file(root)))){
            file.readInt();
            return file.readInt();
        }
    }

    private static void verifyLaydownCheckpoint(Path root)throws Exception{
        long seed=20261020L;
        String account="acct_"+"d".repeat(64);
        var metal=SurvivalCrafting.Item.METAL_STOCK;
        var machine=SurvivalCrafting.Item.MACHINE_PARTS;
        var game=new ArenaSystems(new World(seed,CityLayout.Version.FRONTAGE),false);
        var owner=game.join(10);
        check(game.assignAccount(owner.id,account),"Laydown fixture account");
        owner.x=-30.5;
        owner.y=-1.5;
        var laydown=new World.Device(-31.6,-1.5,ArenaSystems.CARGO_LAYDOWN);
        laydown.ownerKey=account;
        game.world.devices.add(laydown);
        check(game.vehicles.restore(0,-29.995,1.321,0,90,200),"Parked freight fixture");
        HostCheckpoint.save(game,root);
        check(realmVersion(root)==13,"Empty laydown must remain readable as V13");

        for(var item:List.of(metal,machine,machine)){
            check(game.vehicles.loadCargo(0,item.name()),"Load fixture freight");
            check(game.unloadTruck(owner.id,0),"Laydown refused a load below its cap");
        }
        check(game.vehicles.loadCargo(0,machine.name()),"Load fixture fourth truckload");
        var refused=game.unloadTruckResult(owner.id,0);
        check(!refused.accepted()&&refused.laydownLoads()==3,"Laydown did not report its full capacity");
        check(game.withdrawLaydownFreight(owner.id,metal).status()==ArenaSystems.LaydownWithdrawalStatus.TAKEN,
            "Owner could not withdraw stored metal beside the laydown");
        HostCheckpoint.save(game,root);
        check(realmVersion(root)==14,"Stocked laydown must retain its versioned freight");

        var restored=new ArenaSystems(new World(seed,CityLayout.Version.FRONTAGE),false);
        check(HostCheckpoint.load(restored,root),"V14 paired laydown and account restore");
        var resumed=restored.join(10);
        check(restored.assignAccount(resumed.id,account),"Laydown fixture account reopened");
        var sameLaydown=restored.world.devices.stream().filter(d->d.kind==ArenaSystems.CARGO_LAYDOWN)
            .findFirst().orElseThrow();
        check(sameLaydown.storage.snapshot().equals(Map.of(machine,2))&&
            resumed.survival.inventory().equals(Map.of(metal,1))&&
            machine.name().equals(restored.vehicles.cargo(0).resourceType()),
            "Cold restore changed the exact laydown, carried or refused truck load");
        System.out.println("PASS CARGO_LAYDOWN_CHECKPOINT V13 empty, V14 stock, capped receipts and exact custody");
    }

    public static void main(String[] args)throws Exception {
        Path root=Files.createTempDirectory("malefic-cargo-realm-");
        try{
            ArenaSystems game=new ArenaSystems(42L);
            var yard=park(game);
            check(game.loadTruck(10,0,yard.id()),"Cargo loaded");
            for(int tick=0;tick<10;tick++)game.cargo.advance(1_000);
            check(game.cargo.sites().get(yard.id()).stock()==0,"Depo emptied");
            DurableRealm.save(game,root);
            byte[] stored=Files.readAllBytes(DurableRealm.file(root));
            ArenaSystems loaded=new ArenaSystems(42L);
            check(DurableRealm.load(loaded,root),"V2 cargo realm accepted");
            check(yard.resource().equals(loaded.vehicles.cargo(0).resourceType()),
                "Truck lost load after restart");
            check(loaded.cargo.sites().get(yard.id()).stock()==0,
                "Restart spawned free cargo from depleted source yard");
            check(loaded.cargo.time()==10_000,"Refill timer base lost");
            check(!loaded.cargo.load(99,yard.x()+.5,yard.y()+.5,0,yard.id()),
                "No cargo duplication from depleted source");
            check(loaded.vehicles.damageCar(0,125),"Damage parked cargo truck");
            loaded.cargo.advance(0);
            check(loaded.vehicles.cargo(0).resourceType()==null,"Cargo failed ejection after restart");
            check(loaded.cargo.drops().size()==1,"Damaged cargo must survive as a single pickup");
            DurableRealm.save(loaded,root);
            ArenaSystems dropped=new ArenaSystems(42L);
            check(DurableRealm.load(dropped,root),"V2 wreck realm accepted");
            check(dropped.cargo.drops().size()==1&&dropped.cargo.drops().get(0).resource().equals(yard.resource()),
                "Dropped cargo did not survive restart");
            byte[] v2=Files.readAllBytes(DurableRealm.file(root));
            // A byte flip in the newer cargo section must be detected by CRC.
            v2[v2.length-16]^=1;
            Files.write(DurableRealm.file(root),v2);
            ArenaSystems backup=new ArenaSystems(42L);
            check(DurableRealm.load(backup,root),"Validated backup recovered from corrupt cargo overlay");
            check(backup.cargo.sites().get(yard.id()).stock()==0,
                "Backup recovery minted depleted yard cargo");
            System.out.println("PASS CargoRealmPersistenceTest: v2 truck load, yard cooldown, drop and CRC recovery");
            verifyLaydownCheckpoint(root.resolve("laydown"));
        }finally{
            try(var files=Files.walk(root)) {
                files.sorted(Comparator.reverseOrder()).forEach(path->{
                    try{Files.deleteIfExists(path);}catch(IOException ignored){}
                });
            }
        }
    }
}
