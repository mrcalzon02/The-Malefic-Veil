package veil;

import hbnet.Hbnet;
import hbnet.Lines;
import hbnet.Setup;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Real TLS actors and older wire snapshots exercise role assignment and authority across cold restart. */
public final class HarrowerLanTest {
    private static final long SEED=20261020L;
    private static final String HARROWER=FactionClasses.HARROWER_ID;
    private static final CharacterRoster.Faction BEGOTTEN=CharacterRoster.Faction.THE_BEGOTTEN;
    private static final CharacterRoster.Faction UNRAVELED=CharacterRoster.Faction.THE_UNRAVELED;

    public static void main(String[] args) throws Exception {
        var creation=new WorldCreationConfig("Harrower LAN "+UUID.randomUUID().toString().substring(0,8),
            SEED,false,"multi","normal","normal",4,0,CityLayout.Version.FRONTAGE);
        var identity=Files.createTempDirectory("veil-harrower-keys-");
        try {
            var server=Setup.initialize(identity,null);
            char[] secret=Files.readString(identity.resolve("room.secret")).toCharArray();
            var actorKey=new Hbnet.Client(server.fingerprint,"malefic-veil",Hbnet.Identity.create(),secret);
            var observerKey=new Hbnet.Client(server.fingerprint,"malefic-veil",Hbnet.Identity.create(),secret);
            var legacyKey=new Hbnet.Client(server.fingerprint,"malefic-veil",Hbnet.Identity.create(),secret);
            Arrays.fill(secret,'\0');
            try {
                creation.saveNew();
                exercise(server,creation,actorKey,observerKey,legacyKey);
            } finally {
                actorKey.clear();
                observerKey.clear();
                legacyKey.clear();
                clean(creation.directory());
            }
        } finally { clean(identity); }
        localIdentity();
        System.out.println("PASS HARROWER_LAN typed selection, pre-ready denial, 3m host dash, cooldown, legacy peers, cold restart and solo identity");
    }

    private static void exercise(Hbnet.Server transport,WorldCreationConfig creation,Hbnet.Client actorKey,
            Hbnet.Client observerKey,Hbnet.Client legacyKey) throws Exception {
        String account;
        try (var host=new LanServer(0,SEED,creation.directory(),false,HostAiSettings.defaults(),transport);
             var actor=new NetLink("127.0.0.1",host.port(),actorKey);
             var observer=new NetLink("127.0.0.1",host.port(),observerKey)) {
            negotiate(actor,observer);
            account=actor.accountKey();
            check(!account.equals(observer.accountKey()),"Actors must authenticate as distinct players");
            join(actor,BEGOTTEN,actor,observer);
            join(observer,UNRAVELED,actor,observer);
            observer.sceneReady();

            check(observer.selectRole(HARROWER),"Supported client did not send a typed selection request");
            var refused=roleResult(observer,actor,observer);
            check(!refused.accepted()&&observer.selectedRoleId()==null,"Foreign faction got typed role");
            var foreign=attempt(observer,actor,observer);
            check(foreign.status()==NetLink.SkitterStatus.ROLE_REQUIRED&&foreign.cooldownMs()==0,
                "Foreign faction obtained Skitter state");

            actor.choose(4);
            actor.ability();
            actor.ping();
            await(() -> actor.roundTripMs()>=0,"legacy command barrier",actor,observer);
            check(host.match.player(actor.id).classId==0 && actor.selectedRoleId()==null &&
                host.match.selectedRoleId(actor.id)==null,"Numeric/legacy actions assigned Harrower");
            var fallback=PlayerAppearance.resolve(BEGOTTEN,0);
            await(() -> matching(observer,actor,fallback),"Begotten before explicit choice",actor,observer);
            check(fallback.roleId().equals("-"),"Unselected Begotten advertised a typed role");

            check(actor.selectRole(HARROWER),"Valid typed role was not submitted");
            var accepted=roleResult(actor,actor,observer);
            check(accepted.accepted() && HARROWER.equals(actor.selectedRoleId()) &&
                HARROWER.equals(host.match.selectedRoleId(actor.id)),"Host role state does not agree with explicit ACK");
            var selected=PlayerAppearance.resolve(BEGOTTEN,0,HARROWER);
            await(() -> matching(observer,actor,selected),"replicated typed Harrower",actor,observer);
            var premature=attempt(actor,actor,observer);
            check(premature.status()==NetLink.SkitterStatus.NOT_READY&&premature.cooldownMs()==0,
                "Skitter activated before scene admission");

            actor.sceneReady();
            await(() -> host.match.player(actor.id).ready,"ready for first dash",actor,observer);
            // Stage at the documented City A shop. The stock east jamb
            // rejects the request and the original south door admits 3 m.
            var blockedAt=stage(host,actor,41.5,120.25);
            var blocked=attempt(actor,actor,observer);
            check(blocked.status()==NetLink.SkitterStatus.BLOCKED && blocked.cooldownMs()==0 &&
                blocked.pose().equals(blockedAt),"Closed jamb accepted or charged Skitter");
            var lane=stage(host,actor,40.5,121.5);
            var first=attempt(actor,actor,observer);
            check(first.activated()&&first.cooldownMs()==20_000&&first.pose().level()==0 &&
                first.pose().stair()==-1 && Math.abs(first.pose().y()-lane.y()+3)<1e-6 &&
                first.pose().x()==lane.x(),"Receipt does not resolve the complete grounded dash: "+first);
            check(actor.self().walkingPose().equals(first.pose()),
                "Successful receipt preceded the actor's updated SELF");
            await(() -> matching(observer,actor,selected),"dash appeared for second real client",actor,observer);
            check(actor.skitterCooldownMs()>0,"Client cooldown was not initialized");
            var second=attempt(actor,actor,observer);
            check(second.status()==NetLink.SkitterStatus.COOLDOWN&&second.cooldownMs()>0 &&
                second.pose().equals(first.pose()),"Immediate repeat moved or lost active cooldown");
            verifyLegacy(host,legacyKey,actor,observer);
        }
        try (var reopened=new LanServer(0,SEED,creation.directory(),false,HostAiSettings.defaults(),transport);
             var actor=new NetLink("127.0.0.1",reopened.port(),actorKey)) {
            negotiate(actor);
            await(() -> HARROWER.equals(actor.selectedRoleId()),"saved typed role on cold reconnect",actor);
            check(account.equals(actor.accountKey())&&actor.skitterCooldownMs()>0,
                "Cold reconnect lost authenticated role or its readiness timer");
            actor.sceneReady();
            await(() -> reopened.match.player(actor.id).ready,"ready after restart",actor);
            var remaining=attempt(actor,actor);
            check(remaining.status()==NetLink.SkitterStatus.COOLDOWN&&remaining.cooldownMs()>0,
                "Host accepted Skitter again after a cold restart");
        }
    }

    private static CityTraversal.Pose stage(LanServer host,NetLink actor,double x,double z) {
        check(host.match.world.canWalk(x,z),"Invalid shop test position");
        synchronized(host.match){
            var player=host.match.player(actor.id);
            player.x=x;
            player.y=z;
            player.angle=-Math.PI*.5;
            player.resetWalkingPose();
        }
        actor.state(x,z,-Math.PI*.5,0);
        return new CityTraversal.Pose(x,z,0,0,-1);
    }

    private static void verifyLegacy(LanServer host,Hbnet.Client credentials,NetLink actor,NetLink observer)
            throws Exception {
        try (var socket=credentials.connect("127.0.0.1",host.port());
             var reader=new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.US_ASCII));
             var writer=new PrintWriter(socket.getOutputStream(),true,StandardCharsets.US_ASCII)) {
            socket.setSoTimeout(8_000);
            int oldId=Integer.parseInt(packet(reader,p->p.startsWith("WELCOME|"),actor,observer).split("\\|")[1]);
            String prefix="PEER|"+actor.id+"|";
            verifyLegacyShape(reader,prefix,8,actor,observer);
            for (var step : new String[]{"CITY_FLOORS|1","ACTOR_STYLE|1","ACTOR_MOTION|1"}) {
                writer.println(step);
                packet(reader,p->p.equals(step),actor,observer);
                int count=step.startsWith("CITY")?11:step.startsWith("ACTOR_STYLE")?14:16;
                verifyLegacyShape(reader,prefix,count,actor,observer);
            }
            writer.println("FACTION_JOIN|"+BEGOTTEN.name());
            packet(reader,p->p.equals("FACTION_RESULT|OK"),actor,observer);
            writer.println("ROLE_SELECT|"+HARROWER);
            writer.println("SKITTER|1");
            writer.println("PING|23");
            packet(reader,p->p.equals("PONG|23"),actor,observer);
            check(host.match.selectedRoleId(oldId)==null,"Old client sent typed role without negotiation");
        }
    }

    private static void verifyLegacyShape(BufferedReader reader,String prefix,int width,NetLink... clients) throws IOException {
        var fields=packet(reader,p->p.startsWith(prefix)&&p.split("\\|",-1).length==width,clients).split("\\|",-1);
        check(fields[7].equals("0"),"Legacy compatibility class changed");
        if (width>=14)
            check(fields[11].equals(BEGOTTEN.name())&&fields[12].equals("-")&&fields[13].equals(HARROWER),
                "Legacy observer saw an unexpected typed role or changed visual");
    }

    private static String packet(BufferedReader reader,Predicate<String> wanted,NetLink... clients) throws IOException {
        long until=System.nanoTime()+8_000_000_000L;
        while(System.nanoTime()<until) {
            for(var client:clients)client.npcs.clear();
            String line=Lines.read(reader,16384);
            if(line==null)throw new IOException("Legacy peer disconnected");
            check(!line.startsWith("ROLE_STATE|")&&!line.startsWith("ROLE_RESULT|")&&
                !line.startsWith("SKITTER_RESULT|"),"Unsupported client received a typed event");
            if(wanted.test(line))return line;
        }
        throw new IOException("Legacy packet timed out");
    }

    private static void localIdentity() throws Exception {
        var world=UUID.randomUUID();
        try (var firstHost=new LanServer(0,SEED); var secondHost=new LanServer(0,SEED);
             var first=NetLink.localWorld(firstHost.port(),world);
             var second=NetLink.localWorld(secondHost.port(),world)) {
            negotiate(first,second);
            check(firstHost.port()!=secondHost.port()&&first.accountKey().equals(second.accountKey()),
                "Solo world account unexpectedly uses the ephemeral host port");
        }
    }

    private static NetLink.RoleResult roleResult(NetLink client,NetLink... peers)throws Exception {
        await(() -> !client.roleResults.isEmpty(),"role assignment result",peers);
        var result=client.roleResults.remove();
        check(result.roleId().equals(HARROWER),"Unknown role result");
        return result;
    }

    private static NetLink.SkitterResult attempt(NetLink client,NetLink... peers)throws Exception {
        long sequence=client.skitter();
        check(sequence>0,"Negotiated client did not submit Skitter");
        await(() -> !client.skitterResults.isEmpty(),"resolved host Skitter "+sequence,peers);
        var result=client.skitterResults.remove();
        check(result.sequence()==sequence,"Client consumed mismatched Skitter receipt");
        return result;
    }

    private static boolean matching(NetLink observer,NetLink actor,PlayerAppearance expected) {
        var remote=observer.others.get(actor.id);
        return remote!=null&&expected.equals(remote.appearance())&&remote.motion()!=null&&
            remote.walkingPose().equals(actor.self().walkingPose());
    }

    private static void join(NetLink client,CharacterRoster.Faction faction,NetLink... clients)throws Exception {
        client.selectFaction(faction);
        await(() -> faction.name().equals(client.faction()),"faction "+faction,clients);
    }

    private static void negotiate(NetLink... clients)throws Exception {
        for(var client:clients)
            await(() -> client.accountKey()!=null&&client.self()!=null&&client.actorRole()&&
                client.actorMotion()&&client.actorStyle()&&client.cityFloors(),"typed role negotiation",clients);
    }

    private static void await(BooleanSupplier condition,String detail,NetLink... peers)throws Exception {
        long deadline=System.nanoTime()+8_000_000_000L;
        while(System.nanoTime()<deadline) {
            for(var client:peers) {
                check(client.connected(),"Client disconnected during "+detail);
                client.npcs.clear();
            }
            if(condition.getAsBoolean())return;
            Thread.sleep(10);
        }
        throw new AssertionError("Timed out during "+detail);
    }

    private static void check(boolean ok,String message) {
        if(!ok)throw new AssertionError(message);
    }

    private static void clean(Path directory)throws IOException {
        if (!Files.exists(directory)) return;
        try(var files=Files.walk(directory)) {
            for(var path:files.sorted(Comparator.reverseOrder()).toList())Files.delete(path);
        }
    }
}
