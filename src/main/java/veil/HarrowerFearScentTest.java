package veil;

import hbnet.Hbnet;
import hbnet.Lines;
import hbnet.Setup;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import javax.swing.SwingUtilities;

/** Exercises the host query, authenticated wire, and optional packaged desktop HUD. */
public final class HarrowerFearScentTest {
    private static final long SEED = 20261020L;
    private static final String HARROWER = FactionClasses.HARROWER_ID;
    private static final CharacterRoster.Faction BEGOTTEN = CharacterRoster.Faction.THE_BEGOTTEN;
    private static final CharacterRoster.Faction PENITENT = CharacterRoster.Faction.THE_PENITENT;
    private record Point(double x, double y) {}

    private static void verifyAuthority() {
        var arena = new ArenaSystems(new World(SEED, CityLayout.Version.FRONTAGE), false);
        var source = player(arena, 1, BEGOTTEN);
        var target = player(arena, 2, PENITENT);
        var ally = player(arena, 3, BEGOTTEN);
        var nearerEnemy = player(arena, 4, PENITENT);
        var lane = openLane(arena);
        place(source, lane);
        place(target, new Point(lane.x() + 14, lane.y()));
        place(ally, new Point(lane.x(), lane.y() + 2));
        ally.sanity = target.sanity = 29;
        check(arena.fearScent(source.id) == null, "An unselected faction fallback had Scent of Fear");
        check(arena.chooseRole(source.id, HARROWER), "Could not select the typed role");
        check(arena.fearScent(source.id) == FearScent.E, "14 m hostile should be detected instead of closer ally");
        place(nearerEnemy, new Point(lane.x(), lane.y() + 2));
        nearerEnemy.sanity = 29;
        check(arena.fearScent(source.id) == FearScent.S, "The nearest eligible hostile did not win the one-cue sample");
        nearerEnemy.sanity = 100;
        place(target, new Point(lane.x() + 14.01, lane.y()));
        check(arena.fearScent(source.id) == null, "Target beyond 14 m leaked a cue");
        place(target, new Point(lane.x() + 7, lane.y()));
        target.sanity = 30;
        check(arena.fearScent(source.id) == null, "The 30 sanity threshold must be exclusive");
        target.sanity = 29;
        source.ready = false;
        check(arena.fearScent(source.id) == null, "Loading source detected a target");
        source.ready = true;
        source.dead = true;
        check(arena.fearScent(source.id) == null, "Dead source detected a target");
        source.dead = false;
        target.dead = true;
        check(arena.fearScent(source.id) == null, "Dead target was detected");
        target.dead = false;
        target.ready = false;
        check(arena.fearScent(source.id) == null, "Loading target was detected");
        target.ready = true;

        var barricade = new World.Device(lane.x() + 3, lane.y(), ArenaSystems.BARRICADE);
        arena.world.devices.add(barricade);
        check(arena.fearScent(source.id) == null, "Target was detected through a barricade");
        arena.world.devices.remove(barricade);
        check(arena.vehicles.restore(0, lane.x() + 3, lane.y(), 0, 100, 200), "Cannot park cover truck");
        check(arena.fearScent(source.id) == null, "Target was detected through a truck");
        check(arena.vehicles.restore(0, lane.x() + 3, lane.y(), 0, 100, 0), "Cannot remove solid truck cover");
        check(arena.fearScent(source.id) == FearScent.E, "Clear lane did not restore the cue");

        var wall = solidWall(arena.world);
        place(source, wall);
        place(target, new Point(wall.x() + 3, wall.y()));
        check(arena.fearScent(source.id) == null, "Target was detected through seeded solid wall");
        verifyFloorSeparation(arena, source, target);
        check(FearScent.N.relativeLabel(0).equals("LEFT") && FearScent.N.relativeLabel(-Math.PI / 2).equals("AHEAD")
            && FearScent.SE.relativeLabel(0).equals("AHEAD RIGHT"), "HUD compass conversion is incorrect");
        System.out.println("PASS FEAR_SCENT_AUTHORITY range, sanity threshold, role, readiness, factions, floors and cover");
    }

    private static ArenaSystems.Player player(ArenaSystems arena, int id, CharacterRoster.Faction faction) {
        var player = arena.join(id);
        check(arena.assignAccount(id, "acct_" + Integer.toString(id).repeat(64)), "Fixture authentication failed");
        check(arena.enrollFaction(id, faction), "Fixture faction admission failed");
        check(arena.beginLoading(id) && arena.sceneReady(id), "Fixture scene admission failed");
        return player;
    }

    private static Point openLane(ArenaSystems arena) {
        for (int y = 2; y < World.SIZE - 4; y++) for (int x = 2; x < World.SIZE - 16; x++) {
            double px = x + .5, py = y + .5;
            if (!arena.world.canWalk(px, py) || !arena.world.canWalk(px + 14, py)
                || !arena.world.canWalk(px, py + 2) || !arena.clearOnLevel(0, px, py, px + 14.1, py)
                || !arena.clearOnLevel(0, px, py, px, py + 2)) continue;
            boolean clearParking = true;
            for (double dy : new double[]{-.67, 0, .67}) for (double dx : new double[]{2.33, 3, 3.67})
                clearParking &= arena.world.canWalk(px + dx, py + dy);
            if (clearParking && arena.vehicles.states().stream().noneMatch(car -> car.hp() > 0
                && car.x() > px - 1 && car.x() < px + 15 && Math.abs(car.y() - py) < 1)) return new Point(px, py);
        }
        throw new AssertionError("No seeded open lane for exact range and vehicle cover");
    }

    private static Point solidWall(World world) {
        for (int y = 2; y < World.SIZE - 2; y++) for (int x = 2; x < World.SIZE - 5; x++) {
            double px = x + .5, py = y + .5;
            if (world.canWalk(px, py) && world.canWalk(px + 3, py)
                && (world.solid(px + 1, py) || world.solid(px + 2, py))) return new Point(px, py);
        }
        throw new AssertionError("No solid seeded wall with walkable ends");
    }

    private static void verifyFloorSeparation(ArenaSystems arena, ArenaSystems.Player source, ArenaSystems.Player target) {
        var stairs = arena.world.cityTraversal.stairs().stream().filter(stair -> stair.lowerLevel() == 0
            && stair.plot().x() == 6 && stair.plot().y() == 18).findFirst().orElseThrow();
        climb(arena, target, stairs);
        place(source, new Point(target.x + .5, target.y));
        check(target.walkingPose().level() == 1 && source.onGround(), "Fixture did not separate floor levels");
        check(arena.fearScent(source.id) == null, "Target was detected through the upper deck");
        climb(arena, source, stairs);
        double pastLanding = stairs.run() + .9;
        for (int i = 1; i <= 5; i++) {
            double at = stairs.run() + .4 + i * .1;
            check(arena.move(target.id, stairs.worldX(at, 0), stairs.worldY(at, 0), stairs.heading(), 0),
                "Upper room continuation failed");
        }
        check(Math.abs(target.x - stairs.worldX(pastLanding, 0)) < .001 && arena.fearScent(source.id) != null,
            "Same-floor target in the upper room was not detected");
    }

    private static void climb(ArenaSystems arena, ArenaSystems.Player player, CityTraversal.Stair stairs) {
        double start = -.375, end = stairs.run() + .4;
        place(player, new Point(stairs.worldX(start, 0), stairs.worldY(start, 0)));
        int count = (int)Math.ceil((end - start) / .125);
        for (int i = 1; i <= count; i++) {
            double at = start + (end - start) * i / count;
            check(arena.move(player.id, stairs.worldX(at, 0), stairs.worldY(at, 0), stairs.heading(), 0),
                "Authoritative stair movement failed");
        }
    }

    private static void place(ArenaSystems.Player actor, Point point) {
        actor.x = point.x();
        actor.y = point.y();
        actor.angle = 0;
        actor.resetWalkingPose();
    }

    private static void verifyWire(Hbnet.Server transport, char[] secret, boolean hud) throws Exception {
        var harrowerKey = credentials(transport, secret);
        var targetKey = credentials(transport, secret);
        var oldKey = credentials(transport, secret);
        var heartbeats = Executors.newSingleThreadScheduledExecutor();
        try (var host = new LanServer(0, SEED, null, false, HostAiSettings.defaults(), transport);
             var harrower = new NetLink("127.0.0.1", host.port(), harrowerKey);
             var target = new NetLink("127.0.0.1", host.port(), targetKey);
             var old = oldKey.connect("127.0.0.1", host.port());
             var reader = new BufferedReader(new InputStreamReader(old.getInputStream(), StandardCharsets.US_ASCII));
             var writer = new PrintWriter(old.getOutputStream(), true, StandardCharsets.US_ASCII)) {
            old.setSoTimeout(5500);
            heartbeats.scheduleAtFixedRate(() -> {
                harrower.ping();
                target.ping();
                writer.println("PING|1");
            }, 0, 1, TimeUnit.SECONDS);
            int oldId = Integer.parseInt(lineUntil(reader, line -> line.startsWith("WELCOME|"), false).split("\\|")[1]);
            String other = "PEER|" + harrower.id + "|";
            check(lineUntil(reader, line -> line.startsWith(other), false).split("\\|").length == 8,
                "Old peer framing changed");
            writer.println("CITY_FLOORS|1");
            writer.println("ACTOR_STYLE|1");
            writer.println("ACTOR_MOTION|1");
            writer.println("ACTOR_ROLE|1");
            lineUntil(reader, line -> line.equals("ACTOR_ROLE|1"), false);
            check(lineUntil(reader, line -> line.startsWith(other) && line.split("\\|").length == 16, false)
                .startsWith(other), "Typed framing changed");
            writer.println("FACTION_JOIN|" + BEGOTTEN.name());
            writer.println("ROLE_SELECT|" + HARROWER);
            lineUntil(reader, line -> line.equals("ROLE_RESULT|" + HARROWER + "|OK"), false);
            writer.println("SCENE_READY");
            lineUntil(reader, line -> line.equals("SCENE_READY_RESULT|OK"), false);

            ready(harrower, BEGOTTEN);
            ready(target, PENITENT);
            check(harrower.selectRole(HARROWER), "Compatible client could not request Harrower");
            await(() -> HARROWER.equals(harrower.selectedRoleId()), "typed role acknowledgment", harrower, target);
            Point lane = openLane(host.match);
            synchronized (host.match) {
                host.match.world.npcs.clear();
                place(host.match.player(oldId), lane);
                place(host.match.player(harrower.id), lane);
                place(host.match.player(target.id), new Point(lane.x() + 7, lane.y()));
                host.match.player(target.id).sanity = 29;
            }
            await(() -> harrower.fearScent() == FearScent.E, "private east sector", harrower, target);
            long legacyDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FearScent.SAMPLE_MS + 200);
            lineUntil(reader, line -> System.nanoTime() >= legacyDeadline, false);
            check(target.fearScent() == null, "A player without Harrower received a cue");
            check(host.match.fearScent(oldId) == FearScent.E, "Legacy actor has no eligible east cue before enabling it");

            writer.println("FEAR_SCENT_CAP|1");
            lineUntil(reader, line -> line.equals("FEAR_SCENT_CAP|1"), true);
            String east = lineUntil(reader, line -> line.startsWith("FEAR_SCENT|"), true);
            check(east.equals("FEAR_SCENT|E"), "An east sample must transmit only the sector: " + east);
            long eastReceived = System.nanoTime();
            synchronized (host.match) {
                place(host.match.player(target.id), new Point(lane.x(), lane.y() + 2));
            }
            check(lineUntil(reader, line -> line.startsWith("FEAR_SCENT|"), true).equals("FEAR_SCENT|S"),
                "A moved target must produce only its new sector");
            long interval = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - eastReceived);
            check(interval >= FearScent.SAMPLE_MS - 50, "Scent samples arrived too close together: " + interval + " ms");
            await(() -> harrower.fearScent() == FearScent.S, "compatible south sector", harrower, target);
            synchronized (host.match) {
                host.match.player(target.id).sanity = 30;
            }
            check(lineUntil(reader, line -> line.startsWith("FEAR_SCENT|"), true).equals("FEAR_SCENT|NONE"),
                "Recovered sanity should clear the cue at the next sample");
            await(() -> harrower.fearScent() == null, "compatible clear receipt", harrower, target);
            if (hud) {
                synchronized (host.match) {
                    host.match.player(target.id).sanity = 29;
                }
                await(() -> harrower.fearScent() == FearScent.S, "HUD cue", harrower, target);
                verifyHud(harrower);
            }
            System.out.println("PASS FEAR_SCENT_LAN direction-only samples, intervalMs=" + interval +
                ", typed/pre-cap compatibility and allied/non-role privacy");
        } finally {
            heartbeats.shutdownNow();
            harrowerKey.clear();
            targetKey.clear();
            oldKey.clear();
        }
    }

    private static void verifyHud(NetLink harrower) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            var game = MaleficVeil.gpuLanWaterSmokeSession(SEED, harrower);
            try {
                var frame = game.gpuFrame();
                check(frame.passiveAbility().equals("SCENT OF FEAR  " + FearScent.S.relativeLabel(frame.yaw()))
                    && frame.primaryAbility().startsWith("F  SKITTER"), "Packaged HUD did not publish the compatible role cue");
                System.out.println("PASS FEAR_SCENT_HUD " + frame.passiveAbility());
            } finally {
                game.gpuShutdown();
            }
        });
    }

    private static Hbnet.Client credentials(Hbnet.Server transport, char[] secret) throws Exception {
        return new Hbnet.Client(transport.fingerprint, "malefic-veil", Hbnet.Identity.create(), secret);
    }

    private static void ready(NetLink client, CharacterRoster.Faction faction) throws InterruptedException {
        await(() -> client.accountKey() != null && client.self() != null && client.fearScentSupported(),
            "authenticated scent negotiation", client);
        client.selectFaction(faction);
        await(() -> faction.name().equals(client.faction()), "host faction enrollment", client);
        client.sceneReady();
    }

    private static String lineUntil(BufferedReader reader, Predicate<String> expected, boolean allowScent) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (System.nanoTime() < deadline) {
            String line = Lines.read(reader, 16384);
            if (line == null) throw new AssertionError("Legacy peer disconnected unexpectedly");
            check(allowScent || !line.startsWith("FEAR_SCENT"), "Old peer received an unnegotiated scent frame");
            if (expected.test(line)) return line;
        }
        throw new AssertionError("Timed out waiting for a compatible raw packet");
    }

    private static void await(BooleanSupplier condition, String step, NetLink... clients) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (System.nanoTime() < deadline) {
            for (var client : clients) {
                check(client.connected(), "Peer disconnected during " + step);
                client.npcs.clear();
            }
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        throw new AssertionError("Timed out during " + step);
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }

    public static void main(String[] args) throws Exception {
        verifyAuthority();
        var network = Files.createTempDirectory("veil-fear-scent-");
        try {
            var transport = Setup.initialize(network, null);
            char[] secret = Files.readString(network.resolve("room.secret")).toCharArray();
            try {
                verifyWire(transport, secret, Arrays.asList(args).contains("--hud"));
            } finally {
                Arrays.fill(secret, '\0');
            }
        } finally {
            try (var paths = Files.walk(network)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
