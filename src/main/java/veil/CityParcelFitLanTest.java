package veil;

import hbnet.Hbnet;
import hbnet.Lines;
import hbnet.Setup;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static veil.CityParcelFitTest.SEED;
import static veil.CityParcelFitTest.check;

/** Both clients see one selected pair while play uses the original host shop and freight paths. */
public final class CityParcelFitLanTest {
    private static final int KIT=World.ORIGINAL_PICKUP_COUNT, TRUCK=0, YARD=0;
    private static final double BAY_X=118.5, BAY_Z=34.5, PARK_X=121.5;
    private static final String METAL="METAL_STOCK";

    public static void main(String[] args) throws Exception {
        var config=CityParcelFitTest.settings("Live named parcel fit");
        var keys=Files.createTempDirectory("veil-parcel-fit-keys-");
        config.saveNew();
        try {
            var baseline=new World(SEED,CityLayout.Version.FRONTAGE);
            var selected=CityParcelFitTest.prepare(config,baseline,false);
            var fitted=selected.resolve(config,baseline);
            rejectAlteredOffer(selected);
            selected.activate(config,baseline,null);
            var transport=Setup.initialize(keys,null);
            char[] secret=Files.readString(keys.resolve("room.secret")).toCharArray();
            var driver=new Hbnet.Client(transport.fingerprint,"malefic-veil",Hbnet.Identity.create(),secret);
            var observer=new Hbnet.Client(transport.fingerprint,"malefic-veil",Hbnet.Identity.create(),secret);
            Arrays.fill(secret,'\0');
            try {
                play(config,transport,driver,observer,selected,fitted,baseline);
            } finally { driver.clear(); observer.clear(); }
        } finally {
            CityParcelFitTest.clean(config.directory());
            CityParcelFitTest.clean(keys);
        }
        System.out.println("PASS CITY_PARCEL_FIT_LAN two v3 clients, upstairs shop kit, loaded freight drive, cold restart and seeded clear");
    }

    private static void play(WorldCreationConfig config,Hbnet.Server transport,Hbnet.Client first,
            Hbnet.Client second,HostCitySceneSelection selected,World fitted,World baseline) throws Exception {
        Vehicles.State parked;
        int carriedKits;
        try (var host=host(config,transport); var a=join(host,first); var b=join(host,second)) {
            ready(host,a,selected.revision(),fitted);
            ready(host,b,selected.revision(),fitted);
            check(!a.accountKey().equals(b.accountKey()),"Two admitted clients share one account");
            carriedKits=shop(host,a,b);
            parked=warehouse(host,a,b);
            host.saveNow();
        }
        try (var host=host(config,transport); var a=join(host,first)) {
            ready(host,a,selected.revision(),fitted);
            verifySaved(host,a,parked,carriedKits);
        }
        HostCitySceneSelection.clear(config,selected.revision());
        try (var host=host(config,transport); var a=join(host,first)) {
            ready(host,a,null,baseline);
            verifySaved(host,a,parked,carriedKits);
        }
    }

    private static LanServer host(WorldCreationConfig config,Hbnet.Server transport) throws IOException {
        return new LanServer(0,SEED,config.directory(),false,HostAiSettings.defaults(),transport);
    }

    private static NetLink join(LanServer host,Hbnet.Client key) throws IOException {
        return new NetLink("127.0.0.1",host.port(),key);
    }

    private static void ready(LanServer host,NetLink client,String revision,World expected)
            throws InterruptedException {
        await(() -> client.accountKey()!=null && client.cityFloors() && client.self()!=null,
            "authenticated selected-scene snapshot",client);
        check(java.util.Objects.equals(revision,host.citySceneRevision())
            && java.util.Objects.equals(revision,client.citySceneRevision())
            && expected.urbanProps.equals(host.match.world.urbanProps)
            && expected.urbanProps.equals(client.createWorld().urbanProps),
            "Host or client resolved different fitted placements");
        client.selectFaction(CharacterRoster.Faction.THE_UNRAVELED);
        await(() -> "THE_UNRAVELED".equals(client.faction()),"faction",client);
        client.sceneReady();
        await(() -> host.match.player(client.id).ready,"selected revision admitted for play",client);
    }

    private static int shop(LanServer host,NetLink actor,NetLink observer) throws InterruptedException {
        var world=host.match.world;
        var plot=CityParcelFitTest.plot(world,CityParcelFit.SHOP);
        var door=world.city.entrances(plot).stream().filter(e->e.side()==CityLayout.Side.SOUTH).findFirst().orElseThrow();
        var stair=world.cityTraversal.stairs(plot).get(0);
        var kit=world.pickups.get(KIT);
        int initial=actor.self().medkits();

        stage(host,actor,kit.x,kit.y);
        actor.pickup(KIT);
        actor.ping();
        await(() -> actor.roundTripMs()>=0,"directly-below pickup control",actor,observer);
        check(actor.self().medkits()==initial && !kit.taken,"Ground actor collected the fitted shop's upstairs kit");

        var route=SeededCityBaselineTest.groundRoute(host.match,stair,door);
        check(!route.isEmpty(),"The fitted storefront lost the street-to-stair route");
        stage(host,actor,route.get(0).x(),route.get(0).y());
        for (var point:route) move(actor,observer,point.x(),point.y(),0);
        var foot=route.get(route.size()-1);
        double end=stair.run()+.425;
        double x=stair.worldX(end,0), z=stair.worldY(end,0);
        along(actor,observer,foot.x(),foot.y(),x,z);
        move(actor,observer,x,z,Math.atan2(kit.y-z,kit.x-x));
        await(() -> {
            var seen=observer.others.get(actor.id);
            return actor.self().level()==1 && seen!=null && seen.walkingPose().equals(actor.self().walkingPose());
        },"same shop landing on both fitted clients",actor,observer);
        actor.pickup(KIT);
        await(() -> actor.self().medkits()==initial+1 && observer.pickedUp.contains(KIT),
            "exclusive shop kit replicated",actor,observer);
        return initial+1;
    }

    private static Vehicles.State warehouse(LanServer host,NetLink actor,NetLink observer) throws Exception {
        var bay=host.match.cargo.sites().get(YARD);
        check(bay.x()+.5==BAY_X && bay.y()+.5==BAY_Z && bay.stock()==1
            && host.match.world.lineClear(BAY_X,BAY_Z,PARK_X,BAY_Z),"Fitted warehouse lost the original loading bay");
        check(host.match.vehicles.restore(TRUCK,PARK_X,BAY_Z,Math.PI/2,100,200),"Cannot park at fitted east door");
        stage(host,actor,120.375,BAY_Z);
        along(actor,observer,120.375,BAY_Z,119,BAY_Z);
        actor.loadCargo(TRUCK,YARD);
        await(() -> actor.cargoResults.contains("LOAD|OK") && METAL.equals(observer.truckCargo.get(TRUCK))
            && observer.cargoYards.get(YARD)!=null && observer.cargoYards.get(YARD).stock()==0,
            "mounted freight load and depleted pallet",actor,observer);
        along(actor,observer,119,BAY_Z,119.75,BAY_Z);
        actor.ride(TRUCK);
        await(() -> actor.drivenCar()==TRUCK && observer.cars.get(TRUCK).driverId()==actor.id,
            "observer sees the loaded driven truck",actor,observer);
        var view=TruckView.network(observer.cars.get(TRUCK),observer.truckCargo);
        check(view.loaded() && view.cargoInstance().heightOffset()>0,"Visible cargo is not mounted on the truck bed");
        actor.drive(1,0);
        await(() -> observer.cars.get(TRUCK).y()>=BAY_Z+6 && METAL.equals(observer.truckCargo.get(TRUCK)),
            "loaded truck drives six metres along the fitted warehouse",actor,observer);
        actor.drive(0,0);
        await(() -> observer.cars.get(TRUCK).speed()==0,"loaded truck stops",actor,observer);
        actor.exitCar();
        await(() -> observer.cars.get(TRUCK).driverId()<0,"loaded truck dismount",actor,observer);
        var parked=host.match.vehicles.state(TRUCK);
        check(Math.abs(parked.x()-PARK_X)<.00001 && parked.fuel()<100 && parked.hp()==200,
            "The loaded truck suffered collision or left the original lane");
        return parked;
    }

    private static void verifySaved(LanServer host,NetLink client,Vehicles.State parked,int kits)
            throws InterruptedException {
        await(() -> client.pickedUp.contains(KIT) && METAL.equals(client.truckCargo.get(TRUCK))
            && client.cargoYards.get(YARD)!=null,"saved shop and freight results",client);
        var car=host.match.vehicles.state(TRUCK);
        check(client.self().medkits()==kits && client.cargoYards.get(YARD).stock()==0
            && car.x()==parked.x() && car.y()==parked.y() && car.fuel()==parked.fuel()
            && car.driverId()<0,"Cold reopen or clear lost saved activity state");
    }

    private static void stage(LanServer host,NetLink actor,double x,double z) {
        synchronized(host.match) {
            var p=host.match.player(actor.id);
            p.x=x;
            p.y=z;
            p.resetWalkingPose();
        }
    }

    private static void along(NetLink actor,NetLink observer,double ax,double az,double bx,double bz)
            throws InterruptedException {
        int steps=(int)Math.ceil(Math.hypot(bx-ax,bz-az)/.125);
        double heading=Math.atan2(bz-az,bx-ax);
        for (int i=1;i<=steps;i++) {
            double f=i/(double)steps;
            move(actor,observer,ax+(bx-ax)*f,az+(bz-az)*f,heading);
        }
    }

    private static void move(NetLink actor,NetLink observer,double x,double z,double heading)
            throws InterruptedException {
        Thread.sleep(20);
        actor.state(x,z,heading,0);
        await(() -> Math.hypot(actor.self().x()-x,actor.self().y()-z)<.00001
            && Math.abs(actor.self().angle()-heading)<.00001,"accepted move to "+x+","+z,actor,observer);
    }

    private static void await(BooleanSupplier condition,String detail,NetLink... peers)
            throws InterruptedException {
        long deadline=System.nanoTime()+8_000_000_000L;
        while (System.nanoTime()<deadline) {
            for (var peer:peers) {
                check(peer.connected(),"Peer disconnected waiting for "+detail);
                peer.npcs.clear();
            }
            if (condition.getAsBoolean()) return;
            Thread.sleep(12);
        }
        throw new AssertionError("Timed out waiting for "+detail);
    }

    private static void rejectAlteredOffer(HostCitySceneSelection selected) throws Exception {
        var forged=new HostCitySceneSelection(selected.manifest(),selected.edit(),"0".repeat(64));
        var worker=Executors.newSingleThreadExecutor();
        try (var listener=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) {
            var reply=worker.submit(() -> {
                try (var socket=listener.accept();
                     var in=new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.US_ASCII));
                     var out=new PrintWriter(socket.getOutputStream(),true,StandardCharsets.US_ASCII)) {
                    socket.setSoTimeout(7000);
                    out.println(CitySceneWire.offer(forged));
                    return Lines.read(in,CitySceneWire.ACK_LIMIT);
                }
            });
            try (var client=new NetLink("127.0.0.1",listener.getLocalPort())) {
                throw new AssertionError("Client admitted altered v3 result");
            } catch (IOException expected) {
                check(reply.get(8,TimeUnit.SECONDS)==null,"Client acknowledged a forged v3 result");
            }
        } finally { worker.shutdownNow(); }
    }
}
