package veil;

import java.nio.file.*;
import java.util.*;

/** Real crash recovery: a unit exists in exactly one of the two ledgers
 * after a commit, and torn snapshots never combine generations. */
public final class HostCheckpointTest {
    private static void check(boolean ok,String why){if(!ok)throw new AssertionError(why);}
    private static void wipe(Path root)throws Exception{
        try(var files=Files.walk(root))
            {for(Path p:files.sorted(Comparator.reverseOrder()).toList())
                Files.deleteIfExists(p);}
    }
    private static ArenaSystems read(Path root,long seed,String key)throws Exception{
        ArenaSystems restored=new ArenaSystems(seed);
        check(HostCheckpoint.load(restored,root),"No committed world/account pair");
        restored.join(1);
        check(restored.assignAccount(1,key),"Authenticated account not recoverable");
        return restored;
    }
    private static int total(ArenaSystems host,SurvivalCrafting.Item kind){
        int result=host.player(1).survival.count(kind);
        for(World.Device d:host.world.devices)
            if(d.kind==ArenaSystems.STORAGE_CRATE)result+=d.storage.count(kind);
        return result;
    }
    private static void verifyOpeningCheckpoint(Path root)throws Exception{
        long seed=20261020L;
        var layout=CityLayout.Version.FRONTAGE;
        var plot=new HostCitySceneManifest.PlotKey(6,18,"2x2_safe_barricaded-shop");
        var stock=new World(seed,layout);
        var opening=CityOpeningEdit.approved(stock,plot).orElseThrow();
        var edited=new ArenaSystems(new World(seed,layout,opening),false);
        double z=119.5;
        check(!stock.canWalk(41,z)&&edited.world.canWalk(41,z)
            &&!stock.canWalk(41.25,z)&&edited.world.canWalk(41.25,z),
            "Saved vehicle centers must fit only while the accepted opening is installed");
        var resealed=new ArenaSystems(stock,false);
        var seededTruck=resealed.vehicles.state(0);
        HostCheckpoint.save(edited,root);
        HostCheckpoint.verifyGeometry(resealed,root);
        Path current=root.resolve("host-ledger.current"),previous=root.resolve("host-ledger.previous");
        String clearPointer=Files.readString(current);

        check(edited.vehicles.restore(0,41,z,Math.PI/2,77,200)
            &&edited.vehicles.loadCargo(0,"METAL_STOCK"),"Cannot stage loaded truck in the new threshold");
        HostCheckpoint.save(edited,root);
        String occupiedPointer=Files.readString(current);
        byte[] occupiedMirror=Files.readAllBytes(root.resolve("realm.dat"));
        check(Files.readString(previous).equals(clearPointer),"Reseal control requires a compatible previous pair");
        refuseGeometry(resealed,root,"Current host checkpoint");
        check(Files.readString(current).equals(occupiedPointer)&&Files.readString(previous).equals(clearPointer)
            &&Arrays.equals(occupiedMirror,Files.readAllBytes(root.resolve("realm.dat"))),
            "Geometry preflight tried to use the older compatible pair or changed the realm mirror");

        check(edited.vehicles.restore(0,41.25,z,Math.PI/2,71,200)
            &&edited.vehicles.loadCargo(0,"METAL_STOCK"),"Cannot stage second loaded truck position in the threshold");
        HostCheckpoint.save(edited,root);

        var restored=new ArenaSystems(new World(seed,layout,opening),false);
        HostCheckpoint.verifyGeometry(restored,root);
        check(restored.vehicles.state(0).equals(seededTruck),"Geometry preflight mutated the inspected host");
        check(HostCheckpoint.load(restored,root),"Opening checkpoint did not restart");
        checkVehicle(restored,41.25,z,71);

        // Both generations contain a vehicle in the affected tile, so no prior
        // pair can disguise a resealed-world rejection as a successful recovery.
        String currentPointer=Files.readString(current),previousPointer=Files.readString(previous);
        try{
            HostCheckpoint.load(resealed,root);
            throw new AssertionError("Resealed world accepted an obstructed saved vehicle");
        }catch(java.io.IOException expected){
            check(expected.getMessage().contains("No complete host-ledger pair"),"Unexpected reseal failure");
        }
        check(Files.readString(current).equals(currentPointer)&&Files.readString(previous).equals(previousPointer)
            &&resealed.vehicles.state(0).equals(seededTruck),"Rejected reseal changed the saved pair or the target world");

        String interrupted=currentPointer.substring(0,currentPointer.indexOf('|'));
        Files.writeString(root.resolve(interrupted).resolve("accounts.dat"),"interrupted account commit");
        var recovered=new ArenaSystems(new World(seed,layout,opening),false);
        refuseGeometry(recovered,root,"Current host checkpoint");
        check(Files.readString(current).equals(currentPointer),"Geometry preflight repaired a torn commit");
        check(HostCheckpoint.load(recovered,root),"Same-opening checkpoint could not recover its previous generation");
        checkVehicle(recovered,41,z,77);
        check(Files.readString(current).equals(previousPointer),"Recovered generation was not promoted");

        check(edited.vehicles.restore(0,seededTruck.x(),seededTruck.y(),seededTruck.heading(),70,200)
            &&edited.vehicles.loadCargo(0,"METAL_STOCK"),"Cannot stage loaded truck on clear resealed ground");
        HostCheckpoint.save(edited,root);
        HostCheckpoint.verifyGeometry(resealed,root);
        String movedPointer=Files.readString(current);
        Files.write(root.resolve("realm.dat"),occupiedMirror);
        refuseGeometry(resealed,root,"Primary realm file");
        check(Files.readString(current).equals(movedPointer)
            &&Arrays.equals(occupiedMirror,Files.readAllBytes(root.resolve("realm.dat"))),
            "Geometry preflight rewrote a stale realm mirror or a valid current pointer");
    }
    private static void refuseGeometry(ArenaSystems target,Path root,String detail)throws Exception{
        try{
            HostCheckpoint.verifyGeometry(target,root);
            throw new AssertionError("Accepted incompatible geometry during the read-only preflight");
        }catch(java.io.IOException expected){
            check(expected.getMessage().contains(detail),"Unexpected geometry preflight failure");
        }
    }
    private static void checkVehicle(ArenaSystems host,double x,double z,double fuel){
        var vehicle=host.vehicles.state(0);
        check(vehicle.x()==x&&vehicle.y()==z&&vehicle.heading()==Math.PI/2&&vehicle.fuel()==fuel
            &&vehicle.hp()==200&&vehicle.driverId()==-1
            &&"METAL_STOCK".equals(host.vehicles.cargo(0).resourceType()),
            "Opening checkpoint lost vehicle position, condition, or cargo");
    }
    public static void main(String[] args)throws Exception{
        long seed=20261026L;
        String key="acct_"+"f".repeat(64);
        Path root=Files.createTempDirectory("veil-paired-host-");
        try{
            ArenaSystems host=new ArenaSystems(seed);
            ArenaSystems.Player owner=host.join(1);
            check(host.assignAccount(1,key),"Account binding");
            check(owner.survival.acquire(SurvivalCrafting.Item.TIMBER,8,false),
                "Cannot harvest checkpoint resource");
            // The world object is a test fixture, not an in-game structure
            // minting path; the dedicated camp construction test covers that.
            double siteX=Double.NaN,siteY=Double.NaN;
            for(int x=World.SIZE+3;x<World.SIZE+50&&!Double.isFinite(siteX);x++)
                for(int y=2;y<World.SIZE+40;y++)
                    if(host.world.canWalk(x,y)&&!host.world.worldStructureAt(x,y,.55)){
                        siteX=x;siteY=y;break;
                    }
            check(Double.isFinite(siteX),"No legal wilderness fixture location");
            World.Device crate=new World.Device(siteX,siteY,ArenaSystems.STORAGE_CRATE);
            crate.ownerKey=key;
            host.world.devices.add(crate);
            owner.x=siteX+1.2;owner.y=siteY;
            check(host.transferCampStock(1,false,SurvivalCrafting.Item.TIMBER,3),
                "Initial physical ledger transfer failed");
            check(total(host,SurvivalCrafting.Item.TIMBER)==8,"Host gained phantom supply");
            HostCheckpoint.save(host,root);
            check(Files.isRegularFile(root.resolve("host-ledger.current")),
                "No generation pointer committed");
            ArenaSystems first=read(root,seed,key);
            check(first.player(1).survival.count(SurvivalCrafting.Item.TIMBER)==5&&
                first.world.devices.stream().filter(d->d.kind==ArenaSystems.STORAGE_CRATE)
                    .mapToInt(d->d.storage.count(SurvivalCrafting.Item.TIMBER)).sum()==3,
                "The first committed pair was torn");

            // Transfer from the stored physical world to a carried account:
            // both records MUST advance to the same committed generation.
            check(host.transferCampStock(1,true,SurvivalCrafting.Item.TIMBER,2),
                "Crate withdrawal failed");
            HostCheckpoint.save(host,root);
            ArenaSystems second=read(root,seed,key);
            check(second.player(1).survival.count(SurvivalCrafting.Item.TIMBER)==7&&
                second.world.devices.stream().filter(d->d.kind==ArenaSystems.STORAGE_CRATE)
                    .mapToInt(d->d.storage.count(SurvivalCrafting.Item.TIMBER)).sum()==1,
                "Next checkpoint did not include both sides of transfer");
            check(total(second,SurvivalCrafting.Item.TIMBER)==8,
                "Committed transfer minted or deleted physical supplies");

            // Simulate a power loss during a third save. This unreferenced
            // stage must never be mistaken for a committed replacement.
            Path crashed=Files.createDirectory(root.resolve("ledger-stage-incomplete"));
            Files.writeString(crashed.resolve("realm.dat"),"unfinished");
            check(total(read(root,seed,key),SurvivalCrafting.Item.TIMBER)==8,
                "Incomplete save stage changed the ledger head");

            String pointer=Files.readString(root.resolve("host-ledger.current"));
            String directory=pointer.substring(0,pointer.indexOf('|'));
            Files.writeString(root.resolve(directory).resolve("accounts.dat"),
                "corrupted-incomplete-account-file");
            ArenaSystems recovered=read(root,seed,key);
            check(recovered.player(1).survival.count(SurvivalCrafting.Item.TIMBER)==5&&
                recovered.world.devices.stream().filter(d->d.kind==ArenaSystems.STORAGE_CRATE)
                    .mapToInt(d->d.storage.count(SurvivalCrafting.Item.TIMBER)).sum()==3,
                "Recovery combined older physical stock with newer backpack");
            check(total(recovered,SurvivalCrafting.Item.TIMBER)==8,
                "Recovery duplicated previously withdrawn timber");
            // A pointer cannot fall through to mismatched root mirrors.
            Files.writeString(root.resolve("host-ledger.previous"),"corrupt");
            Files.writeString(root.resolve("host-ledger.current"),"also-corrupt");
            try{HostCheckpoint.load(new ArenaSystems(seed),root);
                throw new AssertionError("Double-damaged ledger silently reset");}
            catch(java.io.IOException expected){/* correct fail closed */}
            verifyOpeningCheckpoint(root.resolve("city-opening"));
        }finally{wipe(root);}
        System.out.println("PASS HostCheckpointTest: paired recovery, no duplicated material, same-opening truck restart and recovery, resealed collision rejected");
        if(GGBotCarPack.available())NpcSourceDressingRestartTest.verify();
    }
}
