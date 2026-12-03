package veil;

import hbnet.Hbnet;
import hbnet.Setup;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.zip.CRC32;

/** Two clients exercise the upstairs shop kit, its original pickup protocol, and durable migration. */
public final class CityShopPickupLanTest {
    private static final long SEED = 20261020L;
    private static final int KIT = World.ORIGINAL_PICKUP_COUNT;
    private static final double START = -.375;
    private static final double LANDING = .425;

    private static void check(boolean passed, String detail) {
        if (!passed) throw new AssertionError(detail);
    }

    private static void until(BooleanSupplier condition, String detail) throws InterruptedException {
        long deadline = System.nanoTime() + 6_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(5);
        }
        throw new AssertionError("Timed out: " + detail);
    }

    private static void connect(NetLink link, CharacterRoster.Faction faction) throws InterruptedException {
        until(() -> link.accountKey() != null && link.cityFloors() && link.self() != null, "local client admission");
        link.selectFaction(faction);
        until(() -> link.faction().equals(faction.name()), "bound faction");
        link.sceneReady();
    }

    private static void move(NetLink client, NetLink observer, double x, double z, double yaw)
            throws InterruptedException {
        client.npcs.clear();
        observer.npcs.clear();
        Thread.sleep(12);
        client.state(x, z, yaw, 0);
        until(() -> {
            check(client.connected() && observer.connected(), "Client disconnected during shop route");
            var pose = client.self();
            return Math.hypot(pose.x() - x, pose.y() - z) < .00001 && Math.abs(pose.angle() - yaw) < .00001;
        }, "shop movement " + x + "," + z);
    }

    private static InteractionFocus.Target pickupFocus(World world, CityTraversal.Pose pose, double aim) {
        return InteractionFocus.pick(pose.x(), pose.y(), aim, world.pickupCandidates(pose),
            (x,z,tx,tz) -> world.interactionSight(pose.level(), x, z, tx, tz));
    }

    private static void assertHistoricalFlags(ArenaSystems game) {
        check(game.world.pickups.get(0).taken && !game.world.pickups.get(KIT).taken,
            "Original taken flag was lost or historical weapon slot depleted the upstairs medkit");
    }

    private static void stageLegacyPickupFlags(WorldCreationConfig config) throws IOException {
        ArenaSystems old = new ArenaSystems(SEED, false, CityLayout.Version.FRONTAGE);
        old.world.pickups.remove(KIT);
        old.world.pickups.get(0).taken = true;
        DurableRealm.save(old, config.directory());
        ArenaSystems modern = new ArenaSystems(SEED, false, CityLayout.Version.FRONTAGE);
        check(DurableRealm.load(modern, config.directory()), "Original 170-slot snapshot did not load");
        assertHistoricalFlags(modern);

        Path path = DurableRealm.file(config.directory());
        byte[] original = Files.readAllBytes(path);
        // The fixture has zero devices. Each vehicle row costs two ints and four doubles.
        var fields = ByteBuffer.wrap(original);
        int carsOffset = 24 + Integer.BYTES;
        check(fields.getInt(24) == 0, "Historical fixture unexpectedly contains devices");
        int pickupOffset = carsOffset + Integer.BYTES + fields.getInt(carsOffset) * 40;
        check(fields.getInt(pickupOffset) == KIT, "Unexpected layout for historical pickup flags");
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            int flagsOffset = pickupOffset + Integer.BYTES;
            out.write(original, 0, pickupOffset);
            out.writeInt(KIT + 8);
            out.write(original, flagsOffset, KIT);
            for (int slot = 0; slot < 8; slot++) out.writeBoolean(true);
            int tail = flagsOffset + KIT;
            out.write(original, tail, original.length - Long.BYTES - tail);
            var checksum = new CRC32();
            checksum.update(bytes.toByteArray());
            out.writeLong(checksum.getValue());
        }
        Files.write(path, bytes.toByteArray());
    }

    private static void play(WorldCreationConfig settings, Hbnet.Server tls, Hbnet.Client a, Hbnet.Client b)
            throws Exception {
        String account;
        int claimedMedkits;
        try (var host = new LanServer(0, SEED, settings.directory(), false, HostAiSettings.defaults(), tls);
             var left = new NetLink("127.0.0.1", host.port(), a);
             var right = new NetLink("127.0.0.1", host.port(), b)) {
            connect(left, CharacterRoster.Faction.THE_UNRAVELED);
            connect(right, CharacterRoster.Faction.THE_PENITENT);
            account = left.accountKey();
            assertHistoricalFlags(host.match);
            var world = host.match.world;
            var kit = world.pickups.get(KIT);
            var stair = world.cityTraversal.stairs().stream().filter(s -> s.lowerLevel() == 0
                && s.plot().x() == 6 && s.plot().y() == 18
                && s.plot().template().id().equals("2x2_safe_barricaded-shop")).findFirst().orElseThrow();
            check(kit.kind == 6 && kit.level == 1 && kit.elevation() == 3
                && world.cityTraversal.supports(1, kit.x, kit.y), "Medkit is missing its upper floor");
            var ground = world.city.entrances(stair.plot()).stream().filter(CityLayout.Entrance::roadFacing)
                .map(door -> SeededCityBaselineTest.groundRoute(host.match, stair, door))
                .filter(path -> !path.isEmpty()).findFirst().orElseThrow();
            double end = stair.run() + LANDING;
            double x = stair.worldX(end, 0), z = stair.worldY(end, 0);
            double aim = Math.atan2(kit.y - z, kit.x - x);
            check(Math.hypot(kit.x - x, kit.y - z) < InteractionFocus.PICKUP_REACH && world.canWalk(x,z)
                && world.lineClear(x,z,kit.x,kit.y), "Ground negative control lacks a clear same-projection aim");
            synchronized (host.match) {
                var claimant = host.match.player(left.id);
                claimant.x = ground.get(0).x();
                claimant.y = ground.get(0).y();
                claimant.resetWalkingPose();
                var groundControl = host.match.player(right.id);
                groundControl.x = x;
                groundControl.y = z;
                groundControl.resetWalkingPose();
            }

            var groundPose = moveGroundPeer(right, left, x, z, aim);
            var groundFocus = pickupFocus(right.createWorld(), groundPose.walkingPose(), aim);
            check(groundFocus == null || groundFocus.id() != KIT, "Ground client aimed through the shop floor");
            int groundKits = groundPose.medkits();
            right.pickup(KIT);
            right.ping();
            until(() -> right.roundTripMs() >= 0, "Ground pickup request processed");
            check(!kit.taken && right.self().medkits() == groundKits && !right.pickedUp.contains(KIT),
                "Ground player collected an upstairs kit");

            for (var waypoint : ground) move(left, right, waypoint.x(), waypoint.y(), 0);
            int steps = (int)Math.ceil((end - START) / .125);
            for (int i = 1; i <= steps; i++) {
                double along = START + (end - START) * i / steps;
                move(left, right, stair.worldX(along,0), stair.worldY(along,0), aim);
            }
            var upper = left.self();
            check(upper.level() == 1 && upper.elevation() == 3 && upper.stair() < 0, "Shop deck was not reached");
            var upperFocus = pickupFocus(left.createWorld(), upper.walkingPose(), aim);
            check(upperFocus != null && upperFocus.id() == KIT && upperFocus.name().equals("MEDKIT"),
                "The visible upper room kit was missing from the client E focus");
            claimedMedkits = upper.medkits() + 1;
            left.pickup(KIT);
            until(() -> left.self().medkits() == claimedMedkits && left.pickedUp.contains(KIT)
                && right.pickedUp.contains(KIT), "Both clients observed the one medkit pickup");
            left.pickup(KIT);
            left.ping();
            until(() -> left.roundTripMs() >= 0, "Repeated pickup request processed");
            check(left.self().medkits() == claimedMedkits && right.self().medkits() == groundKits && kit.taken,
                "Repeat or remote pickup duplicated the shared kit");
            host.saveNow();
        }
        try (var host = new LanServer(0, SEED, settings.directory(), false, HostAiSettings.defaults(), tls);
             var reopened = new NetLink("127.0.0.1", host.port(), a)) {
            connect(reopened, CharacterRoster.Faction.THE_UNRAVELED);
            until(() -> reopened.pickedUp.contains(KIT) && reopened.self().medkits() == claimedMedkits,
                "Collected flag and durable medkit inventory after restart");
            check(reopened.accountKey().equals(account) && host.match.world.pickups.get(KIT).taken,
                "Restart did not restore the original owner and depleted kit");
        }
    }

    private static NetLink.Self moveGroundPeer(NetLink ground, NetLink observer, double x, double z, double aim)
            throws InterruptedException {
        move(ground, observer, x, z, aim);
        var self = ground.self();
        check(self.level() == 0 && self.elevation() == 0 && self.stair() < 0, "Ground control wrong floor");
        return self;
    }

    private static void clean(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    public static void main(String[] args) throws Exception {
        var config = new WorldCreationConfig("Shop pickup " + UUID.randomUUID().toString().substring(0, 8),
            SEED, false, "multi", "normal", "normal", 2, 0, CityLayout.Version.FRONTAGE);
        Path network = Files.createTempDirectory("veil-shop-pickup-");
        try {
            var tls = Setup.initialize(network, null);
            char[] key = Files.readString(network.resolve("room.secret")).toCharArray();
            var a = new Hbnet.Client(tls.fingerprint, "malefic-veil", Hbnet.Identity.create(), key);
            var b = new Hbnet.Client(tls.fingerprint, "malefic-veil", Hbnet.Identity.create(), key);
            try {
                config.saveNew();
                try {
                    stageLegacyPickupFlags(config);
                    play(config, tls, a, b);
                } finally {
                    clean(config.directory());
                }
            } finally {
                a.clear();
                b.clear();
                Arrays.fill(key, '\0');
            }
        } finally {
            clean(network);
        }
        System.out.println("PASS CityShopPickupLanTest: historical 170/178 slots, street-to-upper E grab, ground denial, both-client removal, exclusive claim and durable restart");
    }
}
