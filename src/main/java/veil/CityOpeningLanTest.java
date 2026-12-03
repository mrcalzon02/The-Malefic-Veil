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
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** The selected shop doorway changes movement on the same world verified by two LAN clients. */
public final class CityOpeningLanTest {
    private static final long SEED = 20261020L;
    private static final HostCitySceneManifest.PlotKey SHOP =
        new HostCitySceneManifest.PlotKey(6, 18, "2x2_safe_barricaded-shop");
    private static final int KIT = World.ORIGINAL_PICKUP_COUNT;
    private static final double WEST = 39.5, ORIGINAL = 40.5, WIDE = 41.5;
    private static final double STREET = 120.75, ROOM = 119.25;
    private static final double STEP = .125;

    private static void require(boolean valid, String detail) {
        if (!valid) throw new AssertionError(detail);
    }

    private static void until(BooleanSupplier condition, String detail) throws InterruptedException {
        long deadline = System.nanoTime() + 6_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(5);
        }
        throw new AssertionError("Timed out: " + detail);
    }

    private static World ready(LanServer host, NetLink client, CharacterRoster.Faction faction,
                               HostCitySceneSelection chosen) throws InterruptedException {
        until(() -> client.accountKey() != null && client.cityFloors() && client.self() != null,
            "authenticated client and City A floor capability");
        String expected = chosen == null ? null : chosen.revision();
        require(java.util.Objects.equals(client.citySceneRevision(), expected)
            && java.util.Objects.equals(host.citySceneRevision(), expected), "Different host/client scene revision");
        World built = client.createWorld();
        require(built.urbanProps.equals(host.match.world.urbanProps), "Negotiated scene changed before play");
        client.selectFaction(faction);
        until(() -> client.faction().equals(faction.name()), "bound faction");
        client.sceneReady();
        until(() -> host.match.player(client.id).ready, "scene revision acknowledged");
        return built;
    }

    private static void move(NetLink actor, NetLink observer, double x, double z, double heading)
            throws InterruptedException {
        actor.npcs.clear();
        observer.npcs.clear();
        Thread.sleep(12);
        actor.state(x, z, heading, 0);
        until(() -> {
            require(actor.connected() && observer.connected(), "Client disconnected during shop passage");
            var pose = actor.self();
            return Math.hypot(pose.x() - x, pose.y() - z) < .00001 && Math.abs(pose.angle() - heading) < .00001;
        }, "host movement to " + x + "," + z);
    }

    private static void along(NetLink actor, NetLink observer, double ax, double az, double bx, double bz)
            throws InterruptedException {
        int steps = (int)Math.ceil(Math.hypot(bx - ax, bz - az) / STEP);
        double heading = Math.atan2(bz - az, bx - ax);
        for (int i = 1; i <= steps; i++) {
            double fraction = i / (double)steps;
            move(actor, observer, ax + (bx - ax) * fraction, az + (bz - az) * fraction, heading);
        }
    }

    private static void stage(ArenaSystems host, NetLink link, double x) {
        synchronized (host) {
            var actor = host.player(link.id);
            actor.x = x;
            actor.y = STREET;
            actor.resetWalkingPose();
        }
    }

    private static void verifyLanes(World world, boolean wideOpen) {
        require(world.canWalk(ORIGINAL,120) && !world.canWalk(WEST,120)
            && world.canWalk(WIDE,120) == wideOpen, "Unexpected shop doorway collision");
        require(world.lineClear(WIDE,STREET,WIDE,ROOM) == wideOpen, "Doorway sight disagrees with passage");
    }

    private static void rejectFalseResult(HostCitySceneSelection chosen) throws Exception {
        require(chosen.resultRevision() != null, "Test did not activate a typed v2 result");
        var falseResult = new HostCitySceneSelection(chosen.manifest(), chosen.edit(), "0".repeat(64));
        String offered = CitySceneWire.offer(falseResult);
        require(CitySceneWire.read(offered).equals(falseResult), "Control lacks canonical selection encoding");
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            var worker = Executors.newSingleThreadExecutor();
            try {
                var response = worker.submit(() -> {
                    try (var socket = server.accept();
                         var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                         var out = new PrintWriter(socket.getOutputStream(), true, StandardCharsets.US_ASCII)) {
                        socket.setSoTimeout(5000);
                        out.println(offered);
                        return Lines.read(in, CitySceneWire.ACK_LIMIT);
                    }
                });
                try (var impossible = new NetLink("127.0.0.1", server.getLocalPort())) {
                    throw new AssertionError("Client accepted an independently incorrect result revision");
                } catch (IOException expected) {
                    require(response.get(6, TimeUnit.SECONDS) == null, "Client acknowledged a false result revision");
                }
            } finally {
                worker.shutdownNow();
            }
        }
    }

    private static void claimUpperKit(LanServer host, NetLink actor, NetLink observer, World seeded)
            throws InterruptedException {
        var stair = host.match.world.cityTraversal.stairs().stream().filter(flight -> flight.lowerLevel() == 0
            && flight.plot().x() == SHOP.x() && flight.plot().y() == SHOP.z()).findFirst().orElseThrow();
        var seedPlot = seeded.city.plots().stream().filter(plot -> plot.x() == SHOP.x() && plot.y() == SHOP.z())
            .findFirst().orElseThrow();
        var door = seeded.city.entrances(seedPlot).stream().filter(e -> e.side() == CityLayout.Side.SOUTH)
            .findFirst().orElseThrow();
        var route = SeededCityBaselineTest.groundRoute(host.match, stair, door);
        require(!route.isEmpty(), "Selected doorway lost the original walkable stair approach");
        for (var step : route) move(actor,observer,step.x(),step.y(),0);
        double end = stair.run() + .425;
        double x = stair.worldX(end,0), z = stair.worldY(end,0);
        var kit = host.match.world.pickups.get(KIT);
        double heading = Math.atan2(kit.y - z, kit.x - x);
        var foot = route.get(route.size() - 1);
        along(actor,observer,foot.x(),foot.y(),x,z);
        move(actor,observer,x,z,heading);
        var pose = actor.self();
        require(pose.level() == 1 && pose.stair() < 0 && pose.elevation() == 3,
            "Selected door change prevented the original upstairs route");
        actor.pickup(KIT);
        until(() -> actor.self().medkits() == pose.medkits() + 1 && observer.pickedUp.contains(KIT),
            "Selected world retained its shared upstairs medkit");
    }

    private static void play(WorldCreationConfig config, Hbnet.Server tls, Hbnet.Client first,
            Hbnet.Client second, World baseline, HostCitySceneSelection chosen) throws Exception {
        try (var host = new LanServer(0, SEED, config.directory(), false, HostAiSettings.defaults(), tls);
             var left = new NetLink("127.0.0.1", host.port(), first);
             var right = new NetLink("127.0.0.1", host.port(), second)) {
            verifyLanes(ready(host,left,CharacterRoster.Faction.THE_UNRAVELED,chosen),true);
            verifyLanes(ready(host,right,CharacterRoster.Faction.THE_PENITENT,chosen),true);
            stage(host.match,left,WIDE);
            stage(host.match,right,WEST);
            along(left,right,WIDE,STREET,WIDE,ROOM);
            until(() -> {
                var remote = right.others.get(left.id);
                return remote != null && Math.abs(remote.x - WIDE) < .00001 && Math.abs(remote.y - ROOM) < .00001;
            }, "other client observed movement through the widened lane");

            along(right,left,WEST,STREET,WEST,120.25);
            right.state(WEST,120.125,-Math.PI / 2,0);
            right.ping();
            until(() -> right.roundTripMs() >= 0, "west jamb movement attempt processed");
            require(right.self().y() == 120.25, "West jamb accepted movement");

            along(right,left,WEST,120.25,WEST,STREET);
            along(right,left,WEST,STREET,ORIGINAL,STREET);
            along(right,left,ORIGINAL,STREET,ORIGINAL,ROOM);
            along(right,left,ORIGINAL,ROOM,ORIGINAL,STREET);
            claimUpperKit(host,right,left,baseline);
            host.saveNow();
        }
        try (var host = new LanServer(0, SEED, config.directory(), false, HostAiSettings.defaults(), tls);
             var reopened = new NetLink("127.0.0.1", host.port(), first)) {
            verifyLanes(ready(host,reopened,CharacterRoster.Faction.THE_UNRAVELED,chosen),true);
            until(() -> reopened.pickedUp.contains(KIT), "restart retained upstairs activity state");
        }
        HostCitySceneSelection.clear(config,chosen.revision());
        try (var host = new LanServer(0, SEED, config.directory(), false, HostAiSettings.defaults(), tls);
             var reopened = new NetLink("127.0.0.1", host.port(), first)) {
            verifyLanes(ready(host,reopened,CharacterRoster.Faction.THE_UNRAVELED,null),false);
            until(() -> reopened.pickedUp.contains(KIT), "seeded rollback retained upstairs activity state");
        }
    }

    private static void clean(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    public static void main(String[] args) throws Exception {
        var config = new WorldCreationConfig("Doorway LAN " + UUID.randomUUID().toString().substring(0,8),
            SEED,false,"multi","normal","normal",2,0,CityLayout.Version.FRONTAGE);
        Path network = Files.createTempDirectory("veil-doorway-tls-");
        try {
            var tls = Setup.initialize(network,null);
            char[] key = Files.readString(network.resolve("room.secret")).toCharArray();
            var first = new Hbnet.Client(tls.fingerprint,"malefic-veil",Hbnet.Identity.create(),key);
            var second = new Hbnet.Client(tls.fingerprint,"malefic-veil",Hbnet.Identity.create(),key);
            try {
                config.saveNew();
                try {
                    World baseline = new World(SEED,config.cityLayout());
                    var review = HostCitySceneManifest.prepare(config,baseline,SHOP,"1".repeat(64));
                    var edit = CityOpeningEdit.approved(baseline,SHOP).orElseThrow();
                    var selection = HostCitySceneSelection.prepare(config,baseline,review,edit);
                    selection.activate(config,baseline,null);
                    verifyLanes(baseline,false);
                    rejectFalseResult(selection);
                    play(config,tls,first,second,baseline,selection);
                } finally {
                    clean(config.directory());
                }
            } finally {
                first.clear();
                second.clear();
                Arrays.fill(key,'\0');
            }
        } finally {
            clean(network);
        }
        System.out.println("PASS CityOpeningLanTest: typed result rejected before ACK, two verified clients, new lane and jamb, upstairs kit, restart and seeded rollback");
    }
}
