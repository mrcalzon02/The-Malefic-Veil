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

/** Two clients exercise the reference shop and warehouse pickups, plus durable migration. */
public final class CityShopPickupLanTest {
    private static final long SEED = 20261020L;
    private static final int KIT = World.ORIGINAL_PICKUP_COUNT;
    private static final int SALVAGE = KIT + 1;
    private static final double START = -.375;
    private static final double LANDING = .425;
    private static final PickupSite SHOP = new PickupSite(KIT, 6, 18, "2x2_safe_barricaded-shop", 6, 1);
    private static final PickupSite WAREHOUSE = new PickupSite(SALVAGE, 18, 4, "2x2_resource_freight-terminal", 5, 2);

    private record PickupSite(int index, int parcelX, int parcelZ, String template, int kind, int quantity) {
        int count(NetLink.Self pose) { return kind == 6 ? pose.medkits() : pose.supplies(); }
    }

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
        check(game.world.pickups.get(0).taken && !game.world.pickups.get(KIT).taken
            && !game.world.pickups.get(SALVAGE).taken,
            "Original taken flag was lost or historical weapon flags depleted an upper-room item");
    }

    private static void stageLegacyPickupFlags(WorldCreationConfig config) throws IOException {
        ArenaSystems old = new ArenaSystems(SEED, false, CityLayout.Version.FRONTAGE);
        old.world.pickups.subList(KIT, old.world.pickups.size()).clear();
        old.world.pickups.get(0).taken = true;
        DurableRealm.save(old, config.directory());
        ArenaSystems modern = new ArenaSystems(SEED, false, CityLayout.Version.FRONTAGE);
        check(DurableRealm.load(modern, config.directory()), "Original 170-slot snapshot did not load");
        assertHistoricalFlags(modern);
        Path path = DurableRealm.file(config.directory());
        byte[] original = Files.readAllBytes(path);

        var previous = new ArenaSystems(SEED, false, CityLayout.Version.FRONTAGE);
        previous.world.pickups.remove(SALVAGE);
        previous.world.pickups.get(0).taken = true;
        previous.world.pickups.get(KIT).taken = true;
        DurableRealm.save(previous, config.directory());
        check(DurableRealm.load(modern, config.directory()) && modern.world.pickups.get(0).taken
            && modern.world.pickups.get(KIT).taken && !modern.world.pickups.get(SALVAGE).taken,
            "Prior 171-slot snapshot lost a ground/shop flag or depleted the new warehouse salvage");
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

    private static int claim(LanServer host, NetLink collector, NetLink groundPeer, PickupSite site)
            throws InterruptedException {
        var world = host.match.world;
        var item = world.pickups.get(site.index());
        var stair = world.cityTraversal.stairs().stream().filter(s -> s.lowerLevel() == 0
            && s.plot().x() == site.parcelX() && s.plot().y() == site.parcelZ()
            && s.plot().template().id().equals(site.template())).findFirst().orElseThrow();
        check(item.kind == site.kind() && item.level == 1 && item.elevation() == 3
            && world.cityTraversal.supports(1, item.x, item.y), site.template() + " lacks its supported pickup");
        var ground = world.city.entrances(stair.plot()).stream().filter(CityLayout.Entrance::roadFacing)
            .map(door -> SeededCityBaselineTest.groundRoute(host.match, stair, door))
            .filter(path -> !path.isEmpty()).findFirst().orElseThrow();
        double end = stair.run() + LANDING;
        double x = stair.worldX(end, 0), z = stair.worldY(end, 0);
        double aim = Math.atan2(item.y - z, item.x - x);
        check(Math.hypot(item.x - x, item.y - z) < InteractionFocus.PICKUP_REACH && world.canWalk(x,z)
            && world.lineClear(x,z,item.x,item.y), "Ground control lacks a clear same-projection aim");
        synchronized (host.match) {
            var claimant = host.match.player(collector.id);
            claimant.x = ground.get(0).x();
            claimant.y = ground.get(0).y();
            claimant.resetWalkingPose();
            var groundControl = host.match.player(groundPeer.id);
            groundControl.x = x;
            groundControl.y = z;
            groundControl.resetWalkingPose();
        }

        move(groundPeer, collector, x, z, aim);
        var groundPose = groundPeer.self();
        check(groundPose.level() == 0 && groundPose.elevation() == 0 && groundPose.stair() < 0,
            "Ground control wrong floor");
        var groundFocus = pickupFocus(groundPeer.createWorld(), groundPose.walkingPose(), aim);
        check(groundFocus == null || groundFocus.id() != site.index(), "Ground client aimed through the floor");
        int groundCount = site.count(groundPose);
        groundPeer.pickup(site.index());
        move(groundPeer, collector, x, z, aim + .1);
        check(!item.taken && site.count(groundPeer.self()) == groundCount && !groundPeer.pickedUp.contains(site.index()),
            "Ground player collected upstairs " + InteractionFocus.pickupName(site.kind()));

        for (var waypoint : ground) move(collector, groundPeer, waypoint.x(), waypoint.y(), 0);
        int steps = (int)Math.ceil((end - START) / .125);
        for (int i = 1; i <= steps; i++) {
            double along = START + (end - START) * i / steps;
            move(collector, groundPeer, stair.worldX(along,0), stair.worldY(along,0), aim);
        }
        var upper = collector.self();
        check(upper.level() == 1 && upper.elevation() == 3 && upper.stair() < 0, "Upper deck was not reached");
        var upperFocus = pickupFocus(collector.createWorld(), upper.walkingPose(), aim);
        check(upperFocus != null && upperFocus.id() == site.index()
            && upperFocus.name().equals(InteractionFocus.pickupName(site.kind())),
            "Visible upper room item was missing from the client E focus");
        int granted = site.count(upper) + site.quantity();
        collector.pickup(site.index());
        until(() -> site.count(collector.self()) == granted && collector.pickedUp.contains(site.index())
            && groundPeer.pickedUp.contains(site.index()), "Both clients observed the one upper-room pickup");
        collector.pickup(site.index());
        move(collector, groundPeer, x, z, aim + .1);
        check(site.count(collector.self()) == granted && site.count(groundPeer.self()) == groundCount && item.taken,
            "Repeated pickup duplicated the shared upper-room item");
        return granted;
    }

    private static void play(WorldCreationConfig settings, Hbnet.Server tls, Hbnet.Client a, Hbnet.Client b)
            throws Exception {
        String account;
        int claimedMedkits, claimedSupplies;
        try (var host = new LanServer(0, SEED, settings.directory(), false, HostAiSettings.defaults(), tls);
             var left = new NetLink("127.0.0.1", host.port(), a);
             var right = new NetLink("127.0.0.1", host.port(), b)) {
            connect(left, CharacterRoster.Faction.THE_UNRAVELED);
            connect(right, CharacterRoster.Faction.THE_PENITENT);
            account = left.accountKey();
            assertHistoricalFlags(host.match);
            claimedMedkits = claim(host, left, right, SHOP);
            claimedSupplies = claim(host, left, right, WAREHOUSE);
            host.saveNow();
        }
        try (var host = new LanServer(0, SEED, settings.directory(), false, HostAiSettings.defaults(), tls);
             var reopened = new NetLink("127.0.0.1", host.port(), a)) {
            connect(reopened, CharacterRoster.Faction.THE_UNRAVELED);
            until(() -> reopened.pickedUp.contains(KIT) && reopened.pickedUp.contains(SALVAGE)
                && reopened.self().medkits() == claimedMedkits && reopened.self().supplies() == claimedSupplies,
                "Collected flags and both durable inventory grants after restart");
            check(reopened.accountKey().equals(account) && host.match.world.pickups.get(KIT).taken
                && host.match.world.pickups.get(SALVAGE).taken, "Restart did not restore the owner and both depleted pickups");
        }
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
        System.out.println("PASS CityShopPickupLanTest: 170/171/172/178 flags, shop medkit and warehouse supplies, street/stair E grants, ground denial, two-client removal and durable restart");
    }
}
