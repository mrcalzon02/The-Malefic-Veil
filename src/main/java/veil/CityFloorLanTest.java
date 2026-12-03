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
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Two authenticated TCP clients use the same freight-terminal stair and restart safely. */
public final class CityFloorLanTest {
    private static final long SEED = 20261020;
    private static final double LOWER = -.375;
    private static final double LANDING = .31;
    private static final double STEP = .125;
    private static final int FLOOR = CityLayout.SECTION;
    private static final HostCitySceneManifest.PlotKey SHOP =
        new HostCitySceneManifest.PlotKey(6, 18, "2x2_safe_barricaded-shop");

    private static void check(boolean passed, String detail) {
        if (!passed) throw new AssertionError(detail);
    }

    private static void until(BooleanSupplier ready, String detail) throws InterruptedException {
        long deadline = System.nanoTime() + 6_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (ready.getAsBoolean()) return;
            Thread.sleep(5);
        }
        throw new AssertionError("Timed out: " + detail);
    }

    private static boolean at(double x, double y, SeededCityBaselineTest.Point point) {
        return Math.hypot(x - point.x(), y - point.y()) < .00001;
    }

    private static SeededCityBaselineTest.Point point(CityTraversal.Stair stair, double along, double across) {
        return new SeededCityBaselineTest.Point(stair.worldX(along, across), stair.worldY(along, across));
    }

    private static double aim(SeededCityBaselineTest.Point from, SeededCityBaselineTest.Point to) {
        return Math.atan2(to.y() - from.y(), to.x() - from.x());
    }

    private static NetLink.Self move(NetLink client, NetLink observer,
            SeededCityBaselineTest.Point to, double heading)
            throws InterruptedException {
        // Normally the gameplay loop drains actor events every frame.
        client.npcs.clear();
        observer.npcs.clear();
        Thread.sleep(12);
        client.state(to.x(), to.y(), heading, 0);
        until(() -> {
            check(client.connected() && observer.connected(), "LAN peer disconnected during movement");
            var self = client.self();
            return self != null && at(self.x(), self.y(), to) && Math.abs(self.angle() - heading) < .00001;
        }, "server pose for peer " + client.id + " at " + to);
        return client.self();
    }

    private static void observes(NetLink observer, NetLink mover, NetLink.Self pose)
            throws InterruptedException {
        var target = new SeededCityBaselineTest.Point(pose.x(), pose.y());
        until(() -> {
            var remote = observer.others.get(mover.id);
            if (remote == null) return false;
            var observed = remote.walkingPose();
            return at(observed.x(), observed.y(), target) && observed.level() == pose.level()
                && observed.stair() == pose.stair() && Math.abs(pose.elevation() - observed.elevation()) < .00001;
        }, "remote floor and stair pose for " + mover.id);
    }

    private static SeededCityBaselineTest.Point flight(NetLink client, NetLink observer,
            CityTraversal.Stair stair, boolean up) throws InterruptedException {
        double landing = stair.run() + LANDING;
        int steps = (int)Math.ceil((landing - LOWER) / STEP);
        SeededCityBaselineTest.Point lastGround = point(stair, LOWER, 0);
        NetLink.Self pose = null;
        for (int i = 1; i <= steps; i++) {
            double fraction = (up ? i : steps - i) / (double)steps;
            var next = point(stair, LOWER + (landing - LOWER) * fraction, 0);
            pose = move(client, observer, next, stair.heading() + (up ? 0 : Math.PI));
            if (pose.level() == 0 && pose.stair() < 0) lastGround = next;
            if (i == steps / 2) {
                check(pose.stair() == stair.id() && pose.elevation() > .5 && pose.elevation() < 2.5,
                    "Host reported a flat move or an unrelated stair at mid-flight");
                observes(observer, client, pose);
            }
        }
        check(pose != null && pose.level() == (up ? 1 : 0) && pose.stair() < 0
            && pose.elevation() == (up ? FLOOR : 0), "Host did not reach the intended stable floor");
        observes(observer, client, pose);
        return lastGround;
    }

    private static NetLink.ShotEvent fire(NetLink client) throws InterruptedException {
        long sequence = client.fire(0);
        until(() -> client.shots.peek() != null, "shot acknowledgement " + sequence);
        var hit = client.shots.remove();
        check(hit.sequence() == sequence && hit.fired(), "Server did not fire: " + hit);
        return hit;
    }

    private static void connectReady(LanServer host, NetLink client, CharacterRoster.Faction faction,
            HostCitySceneSelection scene, World baseline) throws InterruptedException {
        until(() -> client.accountKey() != null && client.cityFloors() && client.self() != null,
            "authenticated client and negotiated City A floors");
        check(client.seed == SEED && client.cityVersion == CityLayout.Version.FRONTAGE,
            "Wrong city layout in the LAN handshake");
        check(scene.revision().equals(client.citySceneRevision())
            && scene.revision().equals(host.citySceneRevision()), "Client and host picked different scene revisions");
        var generated = client.createWorld();
        check(generated.urbanProps.equals(host.match.world.urbanProps)
            && !generated.urbanProps.equals(baseline.urbanProps), "The negotiated edit is missing from gameplay");
        check(generated.cityTraversal.rooms().equals(baseline.cityTraversal.rooms())
            && generated.cityTraversal.stairs().equals(baseline.cityTraversal.stairs()),
            "The shape-preserving facade unexpectedly changed traversal");
        client.selectFaction(faction);
        until(() -> client.faction().equals(faction.name()), "faction admission");
        client.sceneReady();
        until(() -> host.match.player(client.id).ready, "revision-bound scene ready");
    }

    private static void rejectedHandshake(LanServer host, Hbnet.Client transport,
            HostCitySceneSelection scene, String answer, boolean validAck) throws Exception {
        try (var socket = transport.connect("127.0.0.1", host.port());
             var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
             var out = new PrintWriter(socket.getOutputStream(), true, StandardCharsets.US_ASCII)) {
            socket.setSoTimeout(4000);
            String offered = Lines.read(in, CitySceneWire.MAX_FRAME);
            check(CitySceneWire.read(offered).equals(scene) && host.match.roster().isEmpty(),
                "Server admitted a player before its scene acknowledgment");
            if (validAck) {
                out.println(CitySceneWire.ack(scene.revision()));
                String welcome = Lines.read(in, CitySceneWire.MAX_FRAME);
                check(welcome != null && welcome.startsWith("WELCOME|") && welcome.endsWith("|" + scene.revision()),
                    "Valid acknowledgment did not reach selected-world WELCOME");
            }
            out.println(answer);
            for (String line; (line = Lines.read(in, 16384)) != null; ) {
                check(validAck && !line.startsWith("SCENE_READY_RESULT|OK"), "Rejected scene reached world admission");
            }
            until(() -> host.match.roster().isEmpty(), "rejected scene handshake released its player seat");
        }
    }

    private static void refuseTamperedOffer(HostCitySceneSelection scene) throws IOException {
        String changed = CitySceneWire.offer(scene).replace(scene.revision(), "0".repeat(64));
        try {
            CitySceneWire.read(changed);
            throw new AssertionError("Accepted a different offered scene revision");
        } catch (IOException expected) {
            check(expected.getMessage().contains("revision mismatch"), "Unexpected wire proof failure");
        }
    }

    private static void test(WorldCreationConfig settings, Hbnet.Server tls,
            Hbnet.Client first, Hbnet.Client second, HostCitySceneSelection scene, World baseline) throws Exception {
        String account;
        SeededCityBaselineTest.Point resume;
        try (var host = new LanServer(0, SEED, settings.directory(), false, HostAiSettings.defaults(), tls);
             var left = new NetLink("127.0.0.1", host.port(), first);
             var right = new NetLink("127.0.0.1", host.port(), second)) {
            connectReady(host, left, CharacterRoster.Faction.THE_UNRAVELED, scene, baseline);
            connectReady(host, right, CharacterRoster.Faction.THE_PENITENT, scene, baseline);
            account = left.accountKey();
            check(!account.equals(right.accountKey()), "Two sockets shared one character");

            var world = host.match.world;
            var stair = world.cityTraversal.stairs().stream().filter(candidate ->
                candidate.lowerLevel() == 0 && candidate.plot().x() == 18 && candidate.plot().y() == 4
                    && candidate.plot().template().id().equals("2x2_resource_freight-terminal"))
                .findFirst().orElseThrow();
            var ground = world.city.entrances(stair.plot()).stream().filter(CityLayout.Entrance::roadFacing)
                .map(door -> SeededCityBaselineTest.groundRoute(host.match, stair, door))
                .filter(path -> !path.isEmpty()).findFirst().orElseThrow();
            var street = ground.get(0);
            // Only stage the initial street position. Every subsequent move comes through NetLink.
            synchronized (host.match) {
                for (var client : List.of(left, right)) {
                    var actor = host.match.player(client.id);
                    actor.x = street.x();
                    actor.y = street.y();
                    actor.resetWalkingPose();
                }
            }
            for (var position : ground) {
                move(left, right, position, 0);
                move(right, left, position, 0);
            }
            resume = flight(left, right, stair, true);
            flight(right, left, stair, true);

            double top = stair.run() + LANDING;
            var landing = point(stair, top, 0);
            var target = point(stair, top, 1);
            double heading = aim(landing, target);
            for (int i = 1; i <= 8; i++) move(right, left, point(stair, top, i * STEP), heading);
            move(left, right, landing, heading);
            // Firing into the empty side of the room ends the target's actual arrival grace.
            fire(right);
            int health = right.self().health();
            NetLink.ShotEvent hit = fire(left);
            check(hit.outcome().equals("PLAYER") && hit.targetId() == right.id && hit.damage() > 0,
                "Upper-floor shot did not hit the player in the same room: " + hit);
            until(() -> right.self().health() < health, "victim received upper-floor damage");

            for (int i = 7; i >= 0; i--) move(right, left, point(stair, top, i * STEP), heading);
            flight(right, left, stair, false);
            var foot = point(stair, LOWER, 0);
            check(host.match.clear(foot.x(), foot.y(), landing.x(), landing.y()),
                "Cross-floor negative control has an obstructed horizontal ray");
            move(right, left, foot, aim(foot, landing));
            int upperHealth = left.self().health();
            int lowerAmmo = right.self().pistolClip();
            NetLink.ShotEvent blocked = fire(right);
            check(blocked.outcome().equals("MISS") && blocked.ammo() == lowerAmmo - 1
                && blocked.damage() == 0 && left.self().health() == upperHealth,
                "Ground-to-upper shot crossed the deck: " + blocked);

            check(left.self().level() == 1 && right.self().level() == 0, "Restart fixture lost floor separation");
            host.saveNow();
        }
        try (var host = new LanServer(0, SEED, settings.directory(), false, HostAiSettings.defaults(), tls);
             var reopened = new NetLink("127.0.0.1", host.port(), first)) {
            connectReady(host, reopened, CharacterRoster.Faction.THE_UNRAVELED, scene, baseline);
            check(account.equals(reopened.accountKey()), "Restart did not recover the original account");
            until(() -> {
                var pose = reopened.self();
                return pose != null && at(pose.x(), pose.y(), resume) && pose.level() == 0
                    && pose.stair() < 0 && pose.elevation() == 0;
            }, "upstairs save resumed at its last supported ground position");
            check(host.match.world.canWalk(resume.x(), resume.y()), "Resume landed in blocked ground");
        }
    }

    private static void deleteFixture(Path root) throws Exception {
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    public static void main(String[] args) throws Exception {
        var settings = new WorldCreationConfig("LAN Floors " + UUID.randomUUID().toString().substring(0, 8),
            SEED, false, "multi", "normal", "normal", 2, 0, CityLayout.Version.FRONTAGE);
        Path network = Files.createTempDirectory("veil-floor-lan-keys-");
        try {
            var tls = Setup.initialize(network, null);
            char[] key = Files.readString(network.resolve("room.secret")).toCharArray();
            var first = new Hbnet.Client(tls.fingerprint, "malefic-veil", Hbnet.Identity.create(), key);
            var second = new Hbnet.Client(tls.fingerprint, "malefic-veil", Hbnet.Identity.create(), key);
            try {
                settings.saveNew();
                try {
                    World baseline = new World(SEED, settings.cityLayout());
                    var review = HostCitySceneManifest.prepare(settings, baseline, SHOP, "1".repeat(64));
                    var bay = CityFacadeEdit.allowedBays(baseline, SHOP).stream()
                        .filter(edit -> edit.side() == CityLayout.Side.NORTH && edit.bay() == 1)
                        .findFirst().orElseThrow();
                    var scene = HostCitySceneSelection.prepare(settings, baseline, review, bay);
                    scene.activate(settings, baseline, null);
                    refuseTamperedOffer(scene);
                    try (var host = new LanServer(0, SEED, settings.directory(), false, HostAiSettings.defaults(), tls)) {
                        String wrongRevision = "0".repeat(64);
                        rejectedHandshake(host, first, scene, "CITY_FLOORS|1", false);
                        rejectedHandshake(host, first, scene, CitySceneWire.ack(wrongRevision), false);
                        rejectedHandshake(host, first, scene, CitySceneWire.ready(wrongRevision), true);
                    }
                    test(settings, tls, first, second, scene, baseline);
                } finally {
                    deleteFixture(settings.directory());
                }
            } finally {
                Arrays.fill(key, '\0');
                first.clear();
                second.clear();
            }
        } finally {
            deleteFixture(network);
        }
        System.out.println("PASS CityFloorLanTest: two authenticated clients, exact scene revision and facade, rejected stale or unsupported joins, shared stair, upper-room hit, cross-floor miss, durable ground resume");
    }
}
