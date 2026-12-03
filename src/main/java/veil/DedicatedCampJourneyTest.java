package veil;

import hbnet.Hbnet;
import hbnet.Setup;
import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/** First-session camp progression through the shipped dedicated CLI and authenticated client. */
public final class DedicatedCampJourneyTest {
    private static final String LOCAL = "127.0.0.1";
    private static final long SEED = 20261042L;
    private static final int TIMBER_NODE = 67;
    private static final int FIBER_NODE = 66;
    private static final CharacterRoster.Faction FACTION = CharacterRoster.Faction.THE_UNRAVELED;
    private static final Map<String, Integer> LEFTOVER = Map.of("TIMBER", 1);

    private record Point(double x, double y) {
        boolean matches(NetLink.Self pose) {
            return pose != null && pose.level() == 0 && pose.stair() == -1
                && Math.abs(pose.x() - x) < .00001 && Math.abs(pose.y() - y) < .00001;
        }
    }

    private static final Point ARRIVAL = new Point(1.5, 1.5);
    private static final Point TIMBER_APPROACH = new Point(15, -43.5);
    private static final Point FIBER_APPROACH = new Point(-3, -55.5);
    private static final Point CAMPSITE = new Point(-3, -53);

    private static final class DedicatedHost implements AutoCloseable {
        private final int port;
        private final Path log;
        private final Process process;
        private final PrintWriter console;

        DedicatedHost(Path root, String name) throws IOException {
            try (var reserve = new ServerSocket(0, 1, InetAddress.getByName(LOCAL))) {
                port = reserve.getLocalPort();
            }
            log = root.resolve(name + ".log");
            String classpath = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .map(entry -> Path.of(entry).toAbsolutePath().toString())
                .collect(Collectors.joining(File.pathSeparator));
            String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
            String java = Path.of(System.getProperty("java.home"), "bin", executable).toString();
            process = new ProcessBuilder(java, "-Xmx384m", "-Djava.awt.headless=true",
                "-Dveil.bind=" + LOCAL, "-Dveil.secure=" + root.resolve("tls"),
                "-Dveil.diagnostics.dir=" + root.resolve(name + "-diagnostics"),
                "-cp", classpath, "veil.LanServer", Integer.toString(port), Long.toString(SEED),
                root.resolve("world").toString(), "--ai-count=0")
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            console = new PrintWriter(process.getOutputStream(), true);
        }

        private void awaitOutput(String expected) throws IOException, InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (System.nanoTime() < deadline && process.isAlive()) {
                if (Files.readString(log).contains(expected)) return;
                Thread.sleep(30);
            }
            throw new AssertionError("Dedicated host did not report " + expected + "\n" + Files.readString(log));
        }

        NetLink connect(Hbnet.Client credentials) throws IOException, InterruptedException {
            awaitOutput("Malefic Veil private dedicated host ready.");
            return new NetLink(LOCAL, port, credentials);
        }

        void save() throws IOException, InterruptedException {
            console.println("save");
            awaitOutput("Saved and verified");
        }

        @Override public void close() throws IOException, InterruptedException {
            try {
                if (process.isAlive()) console.println("shutdown");
                if (!process.waitFor(15, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                    throw new AssertionError("Dedicated host did not stop");
                }
                String output = Files.readString(log);
                check(process.exitValue() == 0 && output.contains("Stopped")
                    && !output.contains("HOST_TICK_FAILURE") && !output.contains("UNCAUGHT")
                    && !output.contains("AUTOSAVE FAILED") && !output.contains("Shutdown save failed"),
                    "Dedicated host did not shut down cleanly\n" + output);
            } finally {
                console.close();
            }
        }
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }

    private static void await(NetLink actor, BooleanSupplier condition, String detail)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        long nextPing = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (System.nanoTime() < deadline) {
            check(actor.connected(), "Lost connection during " + detail);
            var pose = actor.self();
            check(pose == null || !pose.dead(), "Character died during " + detail + " at " + pose);
            actor.npcs.clear(); // The native client consumes the NPC event queue every frame.
            if (condition.getAsBoolean()) return;
            if (System.nanoTime() >= nextPing) {
                actor.ping();
                nextPing = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Timed out waiting for " + detail + ", last pose " + actor.self()
            + ", carried " + actor.survivalInventory);
    }

    private static void move(NetLink actor, Point point, double heading) throws InterruptedException {
        actor.state(point.x(), point.y(), heading, 2);
        await(actor, () -> point.matches(actor.self())
            && Math.abs(actor.self().angle() - heading) < .00001, "host movement to " + point);
    }

    private static void walk(NetLink actor, Point aim, double destinationHeading) throws InterruptedException {
        var from = actor.self();
        double dx = aim.x() - from.x();
        double dy = aim.y() - from.y();
        int steps = Math.max(1, (int)Math.ceil(Math.hypot(dx, dy) / .25));
        double heading = Math.atan2(dy, dx);
        for (int step = 1; step < steps; step++) {
            Thread.sleep(60); // A 25 cm step every 60 ms stays within the normal sprint speed.
            move(actor, new Point(from.x() + dx * step / steps, from.y() + dy * step / steps), heading);
        }
        Thread.sleep(60);
        move(actor, aim, destinationHeading);
    }

    private static int harvest(NetLink actor, int node, String material, int count)
            throws InterruptedException {
        await(actor, () -> actor.resourceNodes.containsKey(node), "replicated " + material + " node");
        var source = actor.resourceNodes.get(node);
        check(source.type().equals(material) && source.capacity() == source.remaining(),
            "Unexpected fresh " + material + " source " + source);
        for (int i = 1; i <= count; i++) {
            if (i > 1) Thread.sleep(900);
            actor.harvest(node);
            await(actor, () -> !actor.harvestResults.isEmpty(), "harvest response");
            String result = actor.harvestResults.remove();
            check(result.equals(node + "|OK"), "Harvest " + material + " failed: " + result);
            int gained = i;
            await(actor, () -> actor.survivalInventory.getOrDefault(material, 0) == gained
                && remaining(actor, node) == source.capacity() - gained, "inventory and node depletion");
        }
        return source.capacity() - count;
    }

    private static int remaining(NetLink actor, int node) {
        var resource = actor.resourceNodes.get(node);
        return resource == null ? -1 : resource.remaining();
    }

    private static void craftTent(NetLink actor, String expected) throws InterruptedException {
        actor.craftHand("tent");
        await(actor, () -> !actor.craftResults.isEmpty(), "tent recipe response");
        String result = actor.craftResults.remove();
        check(result.equals("tent|" + expected), "Unexpected tent recipe result " + result);
    }

    private static void buildCamp(NetLink actor, String expected) throws InterruptedException {
        actor.build(ArenaSystems.CAMP_STAKE);
        await(actor, () -> !actor.buildResults.isEmpty(), "camp construction response");
        var result = actor.buildResults.remove();
        check(result.kind() == ArenaSystems.CAMP_STAKE && result.reason().equals(expected),
            "Unexpected camp construction result " + result);
    }

    private static NetLink.DeviceEvent camp(NetLink actor) {
        return actor.structures.stream().filter(d -> d.kind() == ArenaSystems.CAMP_STAKE)
            .findFirst().orElse(null);
    }

    private static void play(Path root, Hbnet.Client credentials, String account) throws Exception {
        NetLink.DeviceEvent built;
        int cash, supplies, timberRemaining, fiberRemaining;
        try (var host = new DedicatedHost(root, "first"); var actor = host.connect(credentials)) {
            await(actor, () -> account.equals(actor.accountKey()) && ARRIVAL.matches(actor.self())
                && actor.cityFloors() && actor.rpg() != null, "authenticated new character and spawn");
            check(actor.rpg().level() == 1 && actor.survivalInventory.isEmpty(),
                "New character has unexpected experience or survival stock");
            actor.selectFaction(FACTION);
            await(actor, () -> FACTION.name().equals(actor.faction()), "faction enrollment");
            actor.sceneReady();
            cash = actor.self().cash();
            supplies = actor.self().supplies();
            actor.harvest(TIMBER_NODE);
            await(actor, () -> !actor.harvestResults.isEmpty(), "out-of-reach harvest response");
            check(actor.harvestResults.remove().equals(TIMBER_NODE + "|NO_TARGET")
                && actor.survivalInventory.isEmpty(), "Remote harvest created resources");
            craftTent(actor, "DENIED");

            walk(actor, TIMBER_APPROACH, -Math.PI / 2);
            timberRemaining = harvest(actor, TIMBER_NODE, "TIMBER", 3);
            walk(actor, FIBER_APPROACH, -Math.PI / 2);
            fiberRemaining = harvest(actor, FIBER_NODE, "FIBER", 4);
            walk(actor, CAMPSITE, Math.PI / 2);
            buildCamp(actor, "REQUIRES_CRAFTED_TENT");
            check(camp(actor) == null && actor.self().cash() == cash && actor.self().supplies() == supplies,
                "Rejected camp placement spent resources or changed the world");
            craftTent(actor, "OK");
            await(actor, () -> actor.survivalInventory.equals(Map.of("TIMBER", 1, "TENT_KIT", 1)),
                "crafted tent and exact primitive ingredient debit");
            buildCamp(actor, "OK");
            await(actor, () -> camp(actor) != null && actor.survivalInventory.equals(LEFTOVER)
                && actor.self().cash() == cash - 35 && actor.self().supplies() == supplies - 1,
                "placed camp, consumed tent and exact host build costs");
            built = camp(actor);
            check(built.hp() > 0 && Math.abs(built.x() + 3) < .00001
                && Math.abs(built.y() + 51.9) < .00001, "Camp was not built at the selected wilderness site");
            host.save();
        }
        try (var host = new DedicatedHost(root, "restart"); var actor = host.connect(credentials)) {
            await(actor, () -> account.equals(actor.accountKey()) && CAMPSITE.matches(actor.self())
                && FACTION.name().equals(actor.faction()) && actor.survivalInventory.equals(LEFTOVER)
                && built.equals(camp(actor)) && remaining(actor, TIMBER_NODE) == timberRemaining
                && remaining(actor, FIBER_NODE) == fiberRemaining, "saved character, camp and harvest depletion");
            check(actor.self().cash() == cash - 35 && actor.self().supplies() == supplies - 1,
                "Restart lost or refunded the construction cost");
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("veil-dedicated-camp-");
        try {
            var transport = Setup.initialize(root.resolve("tls"), null);
            var identity = Hbnet.Identity.create();
            char[] secret = Files.readString(root.resolve("tls/room.secret")).toCharArray();
            var credentials = new Hbnet.Client(transport.fingerprint, "malefic-veil", identity, secret);
            Arrays.fill(secret, '\0');
            try {
                play(root, credentials, "acct_" + identity.id());
            } finally {
                credentials.clear();
            }
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
        System.out.println("PASS DEDICATED_CAMP_JOURNEY fresh authenticated spawn, City A exit, "
            + "harvest, paid tent crafting and construction, exact inventory and node depletion after restart");
    }
}
