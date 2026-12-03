package veil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.zip.CRC32;

/** Direct host authority, collision and account migration for the first Begotten primary. */
public final class HarrowerSkitterTest {
    private static final long SEED=20261020;
    private static final String ACCOUNT="acct_"+"a".repeat(64);
    private static final String ROLE=FactionClasses.HARROWER_ID;
    private static final CharacterRoster.Faction BEGOTTEN=CharacterRoster.Faction.THE_BEGOTTEN;
    private static final HostCitySceneManifest.PlotKey SHOP=
        new HostCitySceneManifest.PlotKey(6,18,"2x2_safe_barricaded-shop");
    private static final double NORTH=-Math.PI/2;

    private static void check(boolean ok,String detail){
        if(!ok)throw new AssertionError(detail);
    }

    private static void stage(ArenaSystems.Player p,double x,double y,double heading){
        p.x=x;p.y=y;p.angle=heading;p.resetWalkingPose();
    }

    private static void denied(ArenaSystems arena,ArenaSystems.Player p,String reason,long cooldown){
        var before=p.walkingPose();
        long grace=p.protectedUntil,lastMove=p.moveAt;
        var result=arena.useSelectedPrimary(p.id);
        check(!result.activated()&&result.reason().equals(reason)&&result.cooldownMs()==cooldown&&
            before.equals(result.pose())&&before.equals(p.walkingPose())&&p.protectedUntil==grace&&p.moveAt==lastMove,
            "Denial changed actor state or returned the wrong result: "+reason+" / "+result);
    }

    private static ArenaSystems.Player eligible(ArenaSystems host,int id){
        var p=host.join(id);
        check(host.assignAccount(id,ACCOUNT)&&host.enrollFaction(id,BEGOTTEN),"Cannot enroll a verified actor");
        return p;
    }

    private static void ready(ArenaSystems host,int id){
        check(host.beginLoading(id)&&host.sceneReady(id),"Cannot ready a host session");
    }

    private static void compatibility(ArenaSystems host,Path path,World world)throws IOException{
        var guest=host.join(1);
        check(!host.chooseRole(guest.id,ROLE),"Guest picked a persistent role");
        denied(host,guest,"ROLE_REQUIRED",0);
        check(host.assignAccount(guest.id,"acct_"+"b".repeat(64))&&
            !host.chooseRole(guest.id,ROLE)&&
            host.enrollFaction(guest.id,CharacterRoster.Faction.THE_UNRAVELED)&&
            !host.chooseRole(guest.id,ROLE)&&host.ability(guest.id),"Harrower eligibility or Warden compatibility failed");
        host.leave(guest.id);

        var begotten=eligible(host,2);
        denied(host,begotten,"ROLE_REQUIRED",0);
        host.choose(begotten.id,4);
        check(begotten.classId==0&&!host.ability(begotten.id)&&host.selectedRoleId(begotten.id)==null&&
            !host.chooseRole(begotten.id,"begotten-devourer"),"Legacy or locked role unexpectedly admitted");
        AccountDirectory.save(host,path);
        byte[] old=Files.readAllBytes(path.resolve("accounts.dat"));
        check(ByteBuffer.wrap(old).getInt(4)==4,"Legacy-only account directory changed version");
        var migrated=new ArenaSystems(world,false);
        check(AccountDirectory.load(migrated,path),"Legacy v4 directory did not load");
        var returning=migrated.join(1);
        check(migrated.assignAccount(returning.id,ACCOUNT)&&migrated.factions.faction(ACCOUNT)==BEGOTTEN&&
            migrated.selectedRoleId(returning.id)==null&&returning.classId==0,
            "Migration granted a role or discarded the original faction/class");
    }

    private static void obstructionAndGrounding(ArenaSystems host,ArenaSystems.Player p){
        stage(p,41.5,120.25,NORTH);
        check(host.world.canWalk(p.x,p.y)&&!host.world.canWalk(p.x,p.y-.088),"Wrong baseline jamb fixture");
        denied(host,p,"BLOCKED",0);

        var car=host.vehicles.states().get(0);
        stage(p,car.x(),car.y(),0);
        check(host.vehicles.enter(p.id,p.x,p.y,car.id()),"Wrong truck fixture");
        denied(host,p,"NOT_GROUNDED",0);
        host.vehicles.disconnect(p.id);

        var stair=host.world.cityTraversal.stairs().stream()
            .filter(s->s.plot().x()==SHOP.x()&&s.plot().y()==SHOP.z()).findFirst().orElseThrow();
        stage(p,stair.worldX(-.16,0),stair.worldY(-.16,0),0);
        check(host.move(p.id,stair.worldX(.12,0),stair.worldY(.12,0),0,0)&&p.walkingPose().stair()==stair.id(),
            "Expected ordinary ground movement to mount the shop stairs");
        denied(host,p,"NOT_GROUNDED",0);
        int moves=(int)Math.ceil((stair.run()+.26-.12)/.19);
        for(int i=1;i<=moves;i++){
            double along=.12+(stair.run()+.26-.12)*i/moves;
            check(host.move(p.id,stair.worldX(along,0),stair.worldY(along,0),0,0),"Cannot climb proof stair");
        }
        check(p.walkingPose().level()==1&&p.walkingPose().stair()<0,"Expected a supported upper floor");
        denied(host,p,"NOT_GROUNDED",0);
    }

    private static void verifyOpenedLane(World baseline){
        var edit=CityOpeningEdit.approved(baseline,SHOP).orElseThrow();
        var widened=new ArenaSystems(new World(SEED,CityLayout.Version.FRONTAGE,edit),false);
        var p=eligible(widened,1);
        check(widened.chooseRole(p.id,ROLE),"Cannot select the widened-world proof actor");
        ready(widened,p.id);
        stage(p,41.5,120.5,NORTH);
        var dash=widened.useSelectedPrimary(p.id);
        check(dash.activated()&&Math.abs(p.x-41.5)<1e-12&&Math.abs(p.y-117.5)<1e-12&&p.onGround(),
            "Dash disagrees with the actual reviewed opening: "+dash);

        // Repeat from a fresh actor with a barricade in the otherwise open lane.
        var clipped=new ArenaSystems(widened.world,false);
        var stopped=eligible(clipped,1);
        check(clipped.chooseRole(stopped.id,ROLE),"Cannot select barricade proof actor");
        ready(clipped,stopped.id);
        stage(stopped,41.5,120.5,NORTH);
        var barrier=new World.Device(41.5,119.5,ArenaSystems.BARRICADE);
        clipped.world.devices.add(barrier);
        try{
            var stop=clipped.useSelectedPrimary(stopped.id);
            double clearance=stopped.y-barrier.y;
            check(stop.activated()&&stop.cooldownMs()==20_000&&clearance>=.52&&clearance<.62,
                "Dash did not stop before the deployed barricade: "+stop);
        }finally{clipped.world.devices.remove(barrier);}
    }

    private static void verifyReconnect(ArenaSystems host,ArenaSystems.Player p,Path path,World world)
            throws IOException {
        stage(p,40.5,121.5,NORTH);
        check(host.move(p.id,40.5,121.45,NORTH,0)&&
            p.motion(host.time()).equals(new PlayerMotion(PlayerMotion.Clip.WALK,18)),
            "Pre-dash walk fixture did not establish locomotion");
        var before=p.walkingPose();
        double athletics=p.distanceTowardAthletics;
        var dash=host.useSelectedPrimary(p.id);
        check(dash.activated()&&dash.reason().equals("OK")&&dash.cooldownMs()==20_000&&
            dash.pose().equals(p.walkingPose())&&Math.abs(dash.pose().y()-before.y()+3)<1e-12&&
            Math.abs(dash.pose().x()-before.x())<1e-12&&p.onGround()&&p.protectedUntil==0&&
            p.moveAt==host.time()&&p.distanceTowardAthletics==athletics&&
            p.motion(host.time()).equals(PlayerMotion.idle(host.time(),p.id)),"Open lane was not a 3 m ground dash: "+dash);
        denied(host,p,"COOLDOWN",20_000);
        host.leave(p.id);
        host.advance(1_000);
        var reconnect=host.join(3);
        check(host.assignAccount(reconnect.id,ACCOUNT)&&ROLE.equals(host.selectedRoleId(reconnect.id))&&
            reconnect.walkingPose().equals(dash.pose())&&host.skitterCooldownMs(reconnect.id)==19_000&&
            host.chooseRole(reconnect.id,ROLE)&&host.skitterCooldownMs(reconnect.id)==19_000,
            "Reconnect or duplicate selection cleared account-bound role, pose or cooldown");
        ready(host,reconnect.id);
        denied(host,reconnect,"COOLDOWN",19_000);
        HostCheckpoint.save(host,path);
        byte[] saved=Files.readAllBytes(path.resolve("accounts.dat"));
        check(ByteBuffer.wrap(saved).getInt(4)==5,"Typed role was not persisted as v5");
        var cold=new ArenaSystems(world,false);
        check(HostCheckpoint.load(cold,path),"Cold host checkpoint with a typed role failed to load");
        var restored=cold.join(4);
        check(cold.assignAccount(restored.id,ACCOUNT)&&ROLE.equals(cold.selectedRoleId(restored.id))&&
            restored.classId==0&&restored.walkingPose().equals(dash.pose()),"Cold role, pose or legacy class changed");
        ready(cold,restored.id);
        denied(cold,restored,"COOLDOWN",19_000);
        for(int i=0;i<19;i++)cold.advance(1000);
        check(cold.skitterCooldownMs(restored.id)==0,"Cooldown did not expire on authoritative time");
        stage(restored,40.5,121.5,NORTH);
        check(cold.useSelectedPrimary(restored.id).activated(),"Primary did not become usable again");

        // Keep CRC valid so rejection proves the cooldown field is bounded during logical readback.
        Path invalid=Files.createDirectory(path.resolve("invalid"));
        ByteBuffer.wrap(saved).putLong(saved.length-16,20_001);
        CRC32 crc=new CRC32();crc.update(saved,0,saved.length-Long.BYTES);
        ByteBuffer.wrap(saved).putLong(saved.length-Long.BYTES,crc.getValue());
        Files.write(invalid.resolve("accounts.dat"),saved);
        try{
            AccountDirectory.load(new ArenaSystems(world,false),invalid);
            throw new AssertionError("Accepted impossible v5 cooldown");
        }catch(IOException expected){
            check(expected.getCause().getMessage().equals("Invalid or duplicate account role"),
                "Invalid role failed for the wrong reason: "+expected);
        }
    }

    private static void verifyGaitAndSelection(ArenaSystems host,ArenaSystems.Player p){
        stage(p,40.5,121.5,NORTH);
        check(host.move(p.id,40.5,121.3,NORTH,0)&&
            p.motion(host.time()).equals(new PlayerMotion(PlayerMotion.Clip.WALK,53)),
            "Unassigned Begotten lost the legacy .96 m cadence");
        var prior=p.walkingPose();
        check(host.chooseRole(p.id,ROLE)&&ROLE.equals(host.selectedRoleId(p.id))&&
            p.motion(host.time()).clip()==PlayerMotion.Clip.IDLE&&p.walkingPose().equals(prior),
            "First loading-time role assignment did not clear gait while preserving pose");
        var first=new PlayerMotion(PlayerMotion.Clip.WALK,75);
        check(host.move(p.id,40.5,121.1,NORTH,0)&&p.motion(host.time()).equals(first),
            "Harrower's first .20 m moved did not use the .68 m stalk cycle");
        check(host.chooseRole(p.id,ROLE)&&p.motion(host.time()).equals(first),
            "Duplicate role selection cleared active stalk phase");
        check(host.move(p.id,40.5,120.9,NORTH,0)&&host.move(p.id,40.5,120.7,NORTH,0)&&
            host.move(p.id,40.5,120.5,NORTH,0)&&
            p.motion(host.time()).equals(new PlayerMotion(PlayerMotion.Clip.WALK,45)),
            "Stalk phase did not wrap after .68 m of ordinary host walking");
    }

    public static void main(String[] args)throws IOException{
        var world=new World(SEED,CityLayout.Version.FRONTAGE);
        var host=new ArenaSystems(world,false);
        Path root=Files.createTempDirectory("veil-skitter-");
        try{
            compatibility(host,root,world);
            var p=host.player(2);
            verifyGaitAndSelection(host,p);
            denied(host,p,"NOT_READY",0);
            ready(host,p.id);
            p.dead=true;
            denied(host,p,"NOT_READY",0);
            p.dead=false;
            obstructionAndGrounding(host,p);
            verifyOpenedLane(world);
            verifyReconnect(host,p,root,world);
        }finally{
            try(var tree=Files.walk(root)){
                for(Path item:tree.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(item);
            }
        }
        System.out.println("PASS HARROWER_SKITTER explicit-role length=3m stalk-cycle=.68m cooldown=20000ms active-and-cold-rejoin v4/v5 jamb/opening/barricade/truck/stair/deck");
    }
}
