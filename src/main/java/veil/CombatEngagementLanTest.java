package veil;

import hbnet.Hbnet;
import hbnet.Setup;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Independently reset engagements through the production signed TLS and combat paths. */
public final class CombatEngagementLanTest {
    private static final long SEED = 20261020L;
    private static final int REPEATS = 21;
    private static final int HEALTH = 100, CLIP = 12, PISTOL_DAMAGE = 25;
    private static final double FOOT = -.375, LANDING = .31, STEP = .125;

    private enum Scenario { UPPER_HIT, CROSS_FLOOR, WALL, EMPTY_CLIP }

    private record Exchange(CityTraversal.Pose shooter, CityTraversal.Pose target, int clip) {}

    private CombatEngagementLanTest() {}

    private static void check(boolean passed, String detail) {
        if (!passed) throw new AssertionError(detail);
    }

    private static void await(NetLink shooter, NetLink target, BooleanSupplier condition, String detail)
            throws InterruptedException {
        long end = System.nanoTime() + 6_000_000_000L;
        while (System.nanoTime() < end) {
            check(shooter.connected() && target.connected(), "Disconnected while " + detail);
            shooter.npcs.clear();
            target.npcs.clear();
            if (condition.getAsBoolean()) return;
            Thread.sleep(5);
        }
        throw new AssertionError("Timed out while " + detail);
    }

    private static boolean samePose(CityTraversal.Pose a, CityTraversal.Pose b) {
        return a.level() == b.level() && a.stair() == b.stair()
            && Math.hypot(a.x() - b.x(), a.y() - b.y()) < .00001
            && Math.abs(a.elevation() - b.elevation()) < .00001;
    }

    private static boolean observed(NetLink shooter, NetLink target, Exchange exchange, int clip, int health) {
        var local = shooter.self();
        var victim = target.self();
        var remote = shooter.others.get(target.id);
        return local != null && victim != null && remote != null
            && local.pistolClip() == clip && local.pistolReserve() == 48
            && victim.health() == health && remote.hp == health && !victim.dead()
            && samePose(local.walkingPose(), exchange.shooter)
            && samePose(victim.walkingPose(), exchange.target)
            && samePose(remote.walkingPose(), exchange.target);
    }

    private static void ground(ArenaSystems.Player player, double x, double y) {
        player.x = x;
        player.y = y;
        player.resetWalkingPose();
        player.distanceTowardAthletics = 0;
    }

    private static void onStair(ArenaSystems match, ArenaSystems.Player player,
                                CityTraversal.Stair stair, boolean upper, double across) {
        ground(player, stair.worldX(FOOT, 0), stair.worldY(FOOT, 0));
        if (!upper) return;
        double top = stair.run() + LANDING;
        int steps = (int)Math.ceil((top - FOOT) / STEP);
        for (int step = 1; step <= steps; step++) {
            double along = FOOT + (top - FOOT) * step / steps;
            check(match.move(player.id, stair.worldX(along, 0), stair.worldY(along, 0), stair.heading(), 0),
                "Could not stage actor on the freight stair");
        }
        int crossSteps = (int)Math.ceil(Math.abs(across) / STEP);
        for (int step = 1; step <= crossSteps; step++) {
            double side = across * step / crossSteps;
            check(match.move(player.id, stair.worldX(top, side), stair.worldY(top, side), stair.heading(), 0),
                "Could not stage actor on the freight landing");
        }
        check(player.walkingPose().level() == 1 && player.walkingPose().stair() == -1,
            "Fixture actor must reach the stable upper floor");
    }

    private static Exchange stage(ArenaSystems match, CityTraversal.Stair stair, NetLink shooter,
                                  NetLink target, Scenario scenario) {
        synchronized (match) {
            var actor = match.player(shooter.id);
            var victim = match.player(target.id);
            actor.shotAt = -100_000;
            victim.hp = HEALTH;
            victim.sanity = 100;
            victim.protectedUntil = 0;
            actor.pistolReserve = 48;
            actor.pistolClip = scenario == Scenario.EMPTY_CLIP ? 0 : CLIP;
            if (scenario == Scenario.WALL) {
                ground(actor, 4.4, 1.5);
                ground(victim, 6.4, 1.5);
                check(!match.clear(actor.x, actor.y, victim.x, victim.y), "Wall control has a clear ray");
            } else {
                boolean upper = scenario != Scenario.CROSS_FLOOR;
                onStair(match, actor, stair, upper, 0);
                onStair(match, victim, stair, true, upper ? 1 : 0);
                check(match.clearOnLevel(upper ? 1 : 0, actor.x, actor.y, victim.x, victim.y),
                    "Clear and cross-floor controls require an unobstructed horizontal ray");
            }
            actor.angle = Math.atan2(victim.y - actor.y, victim.x - actor.x);
            return new Exchange(actor.walkingPose(), victim.walkingPose(), actor.pistolClip);
        }
    }

    private static void engage(ArenaSystems match, CityTraversal.Stair stair, NetLink shooter,
                               NetLink target, Scenario scenario, int repeat) throws InterruptedException {
        String detail = scenario + " case " + repeat;
        shooter.ping();
        target.ping();
        Exchange initial = stage(match, stair, shooter, target, scenario);
        await(shooter, target, () -> observed(shooter, target, initial, initial.clip, HEALTH),
            "replicating the initial conditions for " + detail);
        check(shooter.shots.isEmpty(), "Unexpected shot receipt before " + detail);
        long sequence = shooter.fire(0);
        await(shooter, target, () -> shooter.shots.peek() != null, "receiving the shot receipt for " + detail);

        var receipt = shooter.shots.remove();
        boolean fired = scenario != Scenario.EMPTY_CLIP;
        int clip = initial.clip - (fired ? 1 : 0);
        int damage = scenario == Scenario.UPPER_HIT ? PISTOL_DAMAGE : 0;
        String outcome = switch (scenario) {
            case UPPER_HIT -> "PLAYER";
            case CROSS_FLOOR, WALL -> "MISS";
            case EMPTY_CLIP -> "NO_AMMO";
        };
        check(receipt.sequence() == sequence && receipt.fired() == fired && receipt.ammo() == clip
            && receipt.outcome().equals(outcome) && receipt.damage() == damage
            && receipt.targetId() == (damage > 0 ? target.id : 0), "Incorrect shot receipt for " + detail + ": " + receipt);
        synchronized (match) {
            var actor = match.player(shooter.id);
            var victim = match.player(target.id);
            check(actor.pistolClip == clip && actor.pistolReserve == 48 && victim.hp == HEALTH - damage,
                "Host state disagrees with the receipt for " + detail);
        }
        await(shooter, target, () -> observed(shooter, target, initial, clip, HEALTH - damage),
            "reconciling both clients with the host for " + detail);
    }

    private static void exercise(WorldCreationConfig settings, Hbnet.Server tls, char[] key) throws Exception {
        var first = new Hbnet.Client(tls.fingerprint, "malefic-veil", Hbnet.Identity.create(), key);
        var second = new Hbnet.Client(tls.fingerprint, "malefic-veil", Hbnet.Identity.create(), key);
        try (var host = new LanServer(0, SEED, settings.directory(), false, HostAiSettings.defaults(), tls);
             var a = new NetLink("127.0.0.1", host.port(), first);
             var b = new NetLink("127.0.0.1", host.port(), second)) {
            await(a, b, () -> a.accountKey() != null && b.accountKey() != null && a.cityFloors() && b.cityFloors(),
                "authenticating two floor-aware clients");
            check(!a.accountKey().equals(b.accountKey()), "Two clients shared an authenticated identity");
            a.selectFaction(CharacterRoster.Faction.THE_UNRAVELED);
            b.selectFaction(CharacterRoster.Faction.THE_PENITENT);
            await(a, b, () -> CharacterRoster.Faction.THE_UNRAVELED.name().equals(a.faction())
                && CharacterRoster.Faction.THE_PENITENT.name().equals(b.faction()), "joining opposing factions");
            a.sceneReady();
            b.sceneReady();
            var match = host.match;
            await(a, b, () -> {
                synchronized (match) { return match.player(a.id).ready && match.player(b.id).ready; }
            }, "entering the live world");
            var stair = match.world.cityTraversal.stairs().stream().filter(candidate ->
                candidate.lowerLevel() == 0 && candidate.plot().x() == 18 && candidate.plot().y() == 4
                    && candidate.plot().template().id().equals("2x2_resource_freight-terminal"))
                .findFirst().orElseThrow();
            for (int repeat = 1; repeat <= REPEATS; repeat++) {
                NetLink shooter = repeat % 2 == 1 ? a : b;
                NetLink target = shooter == a ? b : a;
                for (Scenario scenario : Scenario.values()) engage(match, stair, shooter, target, scenario, repeat);
            }
        } finally {
            first.clear();
            second.clear();
        }
    }

    private static void deleteFixture(Path fixture) throws IOException {
        try (var paths = Files.walk(fixture)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    public static void main(String[] args) throws Exception {
        var settings = new WorldCreationConfig("Combat Engagements " + UUID.randomUUID().toString().substring(0, 8),
            SEED, false, "multi", "normal", "normal", 2, 0, CityLayout.Version.FRONTAGE);
        Path network = Files.createTempDirectory("veil-engagement-keys-");
        try {
            var tls = Setup.initialize(network, null);
            char[] key = Files.readString(network.resolve("room.secret")).toCharArray();
            try {
                settings.saveNew();
                try {
                    exercise(settings, tls, key);
                } finally {
                    deleteFixture(settings.directory());
                }
            } finally {
                Arrays.fill(key, '\0');
            }
        } finally {
            deleteFixture(network);
        }
        System.out.printf("PASS COMBAT_ENGAGEMENT_MATRIX engagements=%d upperHit=%d crossFloorMiss=%d "
                + "wallMiss=%d emptyClip=%d signedTLS=true%n", REPEATS * Scenario.values().length,
            REPEATS, REPEATS, REPEATS, REPEATS);
    }
}
