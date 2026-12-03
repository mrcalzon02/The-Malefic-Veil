package veil;

import hbnet.Hbnet;
import hbnet.Setup;
import java.nio.file.*;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;
import java.util.function.BooleanSupplier;

public final class HarvestCheckpointProbe {
    private static final long SEED = 20261042L;
    private static final int TIMBER = 67;
    private static final CharacterRoster.Faction FACTION = CharacterRoster.Faction.THE_UNRAVELED;

    private static void waitFor(NetLink client, BooleanSupplier predicate, String what) throws Exception {
        long deadline = System.nanoTime() + 6_000_000_000L;
        while (System.nanoTime() < deadline && client.connected()) {
            client.npcs.clear();
            if (predicate.getAsBoolean()) return;
            Thread.sleep(15);
        }
        throw new AssertionError("Timed out waiting for " + what);
    }

    private static NetLink connect(LanServer host, Hbnet.Client credential) throws Exception {
        var client = new NetLink("127.0.0.1", host.port(), credential);
        waitFor(client, () -> client.accountKey() != null && client.self() != null, "signed identity");
        return client;
    }

    private static int remaining(NetLink client) { return client.resourceNodes.get(TIMBER).remaining(); }
    private static int carried(NetLink client) { return client.survivalInventory.getOrDefault("TIMBER", 0); }

    private static void exercise(WorldCreationConfig world, Hbnet.Server tls, Hbnet.Client credentials) throws Exception {
        Path journal = world.directory().resolve("wilderness-resources.txt");
        Files.writeString(journal,"WILD_1|"+SEED+"|5000\n");
        int original;
        byte[] lagged;
        try (var host = new LanServer(0, SEED, world.directory(), false, HostAiSettings.defaults(), tls);
             var client = connect(host, credentials)) {
            client.selectFaction(FACTION);
            waitFor(client, () -> FACTION.name().equals(client.faction()), "faction enrollment");
            client.sceneReady();
            waitFor(client, () -> host.match.player(client.id).ready, "world ready");
            synchronized(host.match) {
                var player = host.match.player(client.id);
                player.x = 15;
                player.y = -43.5;
                player.angle = -Math.PI / 2;
                player.resetWalkingPose();
            }
            waitFor(client, () -> client.resourceNodes.containsKey(TIMBER) && client.self().x() == 15,
                "authoritative timber source");
            original = remaining(client);
            host.saveNow();
            lagged = Files.readAllBytes(journal);
            if(!Files.readString(journal).equals("WILD_1|"+SEED+"|5000\n"))
                throw new AssertionError("The old wilderness journal changed during migration");
            client.harvest(TIMBER);
            waitFor(client, () -> carried(client) == 1 && remaining(client) == original - 1, "paid timber grant");
            host.saveNow();
        }
        Files.write(journal, lagged); // Reconstruct the interrupted write after committing the paired ledger.
        try (var host = new LanServer(0, SEED, world.directory(), false, HostAiSettings.defaults(), tls);
             var client = connect(host, credentials)) {
            waitFor(client, () -> client.resourceNodes.containsKey(TIMBER) && carried(client) == 1, "cold paired restore");
            if (remaining(client) != original - 1)
                throw new AssertionError("Committed timber survived but the older resource journal restored the spent unit: "
                    + "carried=" + carried(client) + " expectedRemaining=" + (original - 1) + " actualRemaining=" + remaining(client));
            System.out.println("PASS PAIRED_WILDERNESS_DEPLETION carried=" + carried(client) + " remaining=" + remaining(client));
        }
    }

    private static void clean(Path root) throws Exception {
        if (!Files.isDirectory(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    public static void main(String[] args) throws Exception {
        Path keys = Files.createTempDirectory("veil-harvest-checkpoint-");
        var world = new WorldCreationConfig("Harvest Restore " + UUID.randomUUID().toString().substring(0,8),
            SEED, false, "multi", "normal", "normal", 2, 0, CityLayout.Version.FRONTAGE);
        try {
            world.saveNew();
            var tls = Setup.initialize(keys, null);
            char[] secret = Files.readString(keys.resolve("room.secret")).toCharArray();
            var credentials = new Hbnet.Client(tls.fingerprint, "malefic-veil", Hbnet.Identity.create(), secret);
            Arrays.fill(secret, '\0');
            try { exercise(world, tls, credentials); }
            finally { credentials.clear(); }
        } finally {
            clean(world.directory());
            clean(keys);
        }
    }
}
