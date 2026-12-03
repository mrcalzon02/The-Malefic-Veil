package veil;

import hbnet.Hbnet;
import hbnet.Lines;
import hbnet.Setup;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;

/** Real signed connections, native HUD state, console-only notices and exact cold recovery. */
public final class HostDisconnectLanTest {
    private static final String LOOPBACK="127.0.0.1";
    private static final long SEED=20261020L;
    private static final CharacterRoster.Faction FACTION=CharacterRoster.Faction.THE_UNRAVELED;

    private static void check(boolean passed,String detail){
        if(!passed)throw new AssertionError(detail);
    }
    private static void until(BooleanSupplier ready,String detail)throws InterruptedException{
        long deadline=System.nanoTime()+6_000_000_000L;
        while(System.nanoTime()<deadline){
            if(ready.getAsBoolean())return;
            Thread.sleep(15);
        }
        throw new AssertionError("Timed out: "+detail);
    }
    private static MaleficVeil joinGame(LanServer host,Hbnet.Client credential)throws Exception{
        var game=new AtomicReference<MaleficVeil>();
        var failure=new AtomicReference<Exception>();
        SwingUtilities.invokeAndWait(()->{
            try{
                game.set(MaleficVeil.createGpuSession(new MaleficVeil.GpuLaunch(null,LOOPBACK,host.port(),
                    FACTION,FactionClasses.get("unraveled-warden"),credential)));
            }catch(Exception error){failure.set(error);}
        });
        if(failure.get()!=null)throw failure.get();
        return game.get();
    }
    private static void exercise(WorldCreationConfig settings,Hbnet.Server tls,char[] room)throws Exception{
        var id=Hbnet.Identity.create();
        var victimCredentials=new Hbnet.Client(tls.fingerprint,"malefic-veil",id,room);
        var observerCredentials=new Hbnet.Client(tls.fingerprint,"malefic-veil",Hbnet.Identity.create(),room);
        var legacyCredentials=new Hbnet.Client(tls.fingerprint,"malefic-veil",Hbnet.Identity.create(),room);
        String retainedAccount;
        int earnedCash,earnedSupplies;
        try{
            try(var host=new LanServer(0,SEED,settings.directory(),false,HostAiSettings.defaults(),tls);
                var observer=new NetLink(LOOPBACK,host.port(),observerCredentials);
                var legacy=legacyCredentials.connect(LOOPBACK,host.port());
                var lines=new BufferedReader(new InputStreamReader(legacy.getInputStream(),StandardCharsets.US_ASCII))){
                legacy.setSoTimeout(7000);
                check(Lines.read(lines,16384).startsWith("WELCOME|"),"Older game handshake changed");
                until(()->observer.accountKey()!=null&&observer.self()!=null,"observer signed admission");
                retainedAccount=observer.accountKey();
                observer.selectFaction(FACTION);
                until(()->FACTION.name().equals(observer.faction()),"observer faction");
                observer.choose(0);
                observer.sceneReady();
                until(()->observer.rpg()!=null&&observer.rpg().protectionMs()>0,"observer live scene");
                int cash=observer.self().cash(), supplies=observer.self().supplies();
                observer.ability();
                until(()->observer.self().cash()==cash+35&&observer.self().supplies()==supplies+1,"earned Warden state");
                earnedCash=observer.self().cash();earnedSupplies=observer.self().supplies();
                MaleficVeil game=joinGame(host,victimCredentials);
                try{
                    String account="acct_"+id.id();
                    var actor=host.match.roster().stream().filter(p->account.equals(p.accountKey)).findFirst().orElseThrow();
                    synchronized(host.match){
                        actor.protectedUntil=0;
                        host.match.damage(actor,1000,0);
                    }
                    until(()->game.gpuFrame().dead()&&game.gpuFrame().connected(),"downed native gameplay frame");
                    check(host.kick(actor.id),"Local moderator could not kick the signed actor");
                    until(()->!game.gpuFrame().connected(),"native frame disconnect");
                    check(game.gpuDisconnectTitle().equals("REMOVED BY HOST"),"Native HUD did not receive the kick title");
                    check(observer.connected(),"Kick disconnected an unrelated peer");
                    observer.ping();
                    until(()->observer.roundTripMs()>=0,"surviving peer heartbeat");
                    host.close();
                    until(()->!observer.connected(),"observer graceful shutdown");
                    check(observer.disconnectTitle().equals("HOST SHUT DOWN"),"Observer lost the shutdown reason");
                    int terminal=0;
                    for(String line;(line=Lines.read(lines,16384))!=null;){
                        // The old reader can ignore an unknown terminal opcode.
                        if(line.equals("SESSION_END|1|SHUTDOWN"))terminal++;
                    }
                    check(terminal==1,"Graceful shutdown did not deliver exactly one terminal frame before EOF");
                }finally{game.gpuShutdown();SwingUtilities.invokeAndWait(()->{});}
            }
            try(var host=new LanServer(0,SEED,settings.directory(),false,HostAiSettings.defaults(),tls);
                var after=new NetLink(LOOPBACK,host.port(),observerCredentials)){
                until(()->retainedAccount.equals(after.accountKey())&&after.self()!=null
                    &&after.self().cash()==earnedCash&&after.self().supplies()==earnedSupplies,"cold rejoin earned state");
                check(after.disconnectTitle().equals("HOST CONNECTION LOST"),"A new connection inherited an old disconnect reason");
            }
        }finally{
            victimCredentials.clear();observerCredentials.clear();legacyCredentials.clear();
        }
    }

    public static void main(String[] args)throws Exception{
        check(HostDisconnect.read("SESSION_END|1|KICKED")==HostDisconnect.KICKED
            &&HostDisconnect.read("SESSION_END|2|KICKED")==null
            &&HostDisconnect.read("SESSION_END|1|SHUTDOWN|")==null
            &&HostDisconnect.read("SESSION_END|1|arbitrary-text")==null,"Malformed reason could change the HUD");
        var settings=new WorldCreationConfig("Disconnect Notice "+UUID.randomUUID().toString().substring(0,8),
            SEED,false,"multi","normal","normal",4,0,CityLayout.Version.FRONTAGE);
        Path network=Files.createTempDirectory("veil-disconnect-notice-");
        char[] room=null;
        try{
            var tls=Setup.initialize(network,null);
            room=Files.readString(network.resolve("room.secret")).toCharArray();
            settings.saveNew();
            exercise(settings,tls,room);
        }finally{
            if(room!=null)Arrays.fill(room,'\0');
            for(Path fixture:java.util.List.of(settings.directory(),network))if(Files.isDirectory(fixture))
                try(var files=Files.walk(fixture)){
                    for(Path file:files.sorted(Comparator.reverseOrder()).toList())Files.delete(file);
                }
        }
        System.out.println("PASS HOST_DISCONNECT_NOTICE signed kick HUD, shutdown frame before EOF, isolated peer, and exact cold rejoin");
    }
}
