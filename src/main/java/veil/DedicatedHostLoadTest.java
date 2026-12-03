package veil;

import hbnet.Hbnet;
import hbnet.Setup;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** A separate production host process and signed NetLink clients, using loopback TLS. */
public final class DedicatedHostLoadTest {
    private static final long SEED = 20261020L;
    private static final long STEP_NS = TimeUnit.MILLISECONDS.toNanos(125);
    private static final long TIMEOUT_NS = TimeUnit.SECONDS.toNanos(8);
    // Stay within the production Hbnet per-address admission limit.
    private static final int ADMISSIONS_PER_WINDOW = 12;
    private static final long ADMISSION_WINDOW_NS = TimeUnit.SECONDS.toNanos(61);
    private static final String LOCAL = "127.0.0.1";
    private static final CharacterRoster.Faction FACTION = CharacterRoster.Faction.THE_UNRAVELED;
    private static final PlayerAppearance APPEARANCE = PlayerAppearance.resolve(FACTION, 0);

    private record Options(int players, int seconds, Path evidence) {
        static Options read(String[] args) {
            int players = 16, seconds = 20;
            Path evidence = null;
            for (String arg : args) {
                if (arg.startsWith("--players=")) players = Integer.parseInt(arg.substring("--players=".length()));
                else if (arg.startsWith("--seconds=")) seconds = Integer.parseInt(arg.substring("--seconds=".length()));
                else if (arg.startsWith("--evidence=")) evidence = Path.of(arg.substring("--evidence=".length()));
                else throw new IllegalArgumentException("Use --players=4..16 --seconds=12..7200 [--evidence=directory]");
            }
            if (players < 4 || players > 16 || seconds < 12 || seconds > 7200)
                throw new IllegalArgumentException("Players must be 4..16 and seconds 12..7200");
            return new Options(players, seconds, evidence);
        }
    }

    private record Point(double x, double z) {
        boolean matches(double actualX, double actualZ) {
            return Math.abs(x - actualX) < .00001 && Math.abs(z - actualZ) < .00001;
        }
    }

    private record Saved(Point point, int cash, int supplies, Map<String, Integer> inventory) {
        static Saved read(NetLink client) {
            var self = client.self();
            return new Saved(new Point(self.x(), self.y()), self.cash(), self.supplies(),
                Map.copyOf(client.survivalInventory));
        }
    }

    private static final class Seat {
        final String account;
        final Hbnet.Client credentials;
        int index, pending = -1, commands, acknowledgements, reconnects;
        long sentAt, nextMove, nextPing, nextSupply, provisionSent;
        int provisionCount;
        String provision;
        boolean walking, provisionAccepted;
        NetLink client;

        Seat(String account, Hbnet.Client credentials, int index) {
            this.account = account;
            this.credentials = credentials;
            this.index = index;
        }

        void disconnect() throws IOException {
            if (client != null) client.close();
            client = null;
            walking = false;
        }
    }

    private static final class Host implements AutoCloseable {
        final int port;
        final Path log;
        final Process process;
        final PrintWriter console;
        final ArrayDeque<Long> admissions = new ArrayDeque<>();

        Host(Path world, Path tls, Path diagnostics, Path log) throws IOException {
            this.log = log;
            try (var reserve = new ServerSocket(0, 1, InetAddress.getByName(LOCAL))) {
                port = reserve.getLocalPort();
            }
            String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
            String java = Path.of(System.getProperty("java.home"), "bin", executable).toString();
            process = new ProcessBuilder(java, "-Xmx384m", "-Djava.awt.headless=true", "-Dveil.bind=" + LOCAL,
                "-Dveil.secure=" + tls, "-Dveil.diagnostics.dir=" + diagnostics,
                "-cp", System.getProperty("java.class.path"), "veil.LanServer", Integer.toString(port),
                Long.toString(SEED), world.toString(), "--ai-count=0")
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            console = new PrintWriter(process.getOutputStream(), true);
        }

        void request(String command) {
            check(process.isAlive(), "Dedicated host exited before " + command);
            console.println(command);
            check(!console.checkError(), "Dedicated host lost its console");
        }

        List<String> lines() throws IOException { return Files.readAllLines(log); }

        @Override public void close() throws IOException, InterruptedException {
            try {
                if (process.isAlive()) console.println("shutdown");
                if (!process.waitFor(20, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    throw new IOException("Dedicated host did not shut down cleanly");
                }
                if (process.exitValue() != 0) throw new IOException("Dedicated host exit " + process.exitValue());
                var output = lines();
                if (!output.contains("Stopped") || output.stream().anyMatch(line ->
                    line.contains("HOST_TICK_FAILURE") || line.contains("UNCAUGHT") ||
                    line.contains("AUTOSAVE FAILED") || line.contains("Shutdown save failed") ||
                    line.contains("Admin command rejected")))
                    throw new IOException("Dedicated host reported a runtime or shutdown failure: " + tail(log));
            } finally {
                console.close();
            }
        }
    }

    private final Options options;
    private final List<Seat> seats = new ArrayList<>();
    private final List<Point> route = buildRoute();
    private final long[] latency = new long[5001];
    private long samples, durationNs, admissionWaitNs, pings, supplies;
    private int maxLatency;

    private DedicatedHostLoadTest(Options options) { this.options = options; }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static List<Point> buildRoute() {
        var vertices = List.of(new Point(1.5, 5.5), new Point(4.5, 5.5),
            new Point(4.5, 22.5), new Point(1.5, 22.5));
        var result = new ArrayList<Point>();
        for (int i = 0; i < vertices.size(); i++) {
            Point a = vertices.get(i), b = vertices.get((i + 1) % vertices.size());
            int steps = (int)Math.ceil(Math.hypot(b.x-a.x, b.z-a.z) / .16);
            for (int t = 0; t < steps; t++)
                result.add(new Point(a.x + (b.x-a.x)*t/steps, a.z + (b.z-a.z)*t/steps));
        }
        return List.copyOf(result);
    }

    private void fixture(WorldCreationConfig config, Hbnet.Server tls, char[] roomKey)
            throws IOException, GeneralSecurityException {
        var initial = new ArenaSystems(SEED, false, config.cityLayout());
        var parked = initial.vehicles.states();
        for (Point point : route) {
            check(initial.world.canWalk(point.x, point.z)
                && parked.stream().noneMatch(car -> Math.hypot(car.x()-point.x, car.y()-point.z) < .9),
                "Northwest road circuit is obstructed at " + point);
        }
        for (int i = 0; i < options.players; i++) {
            var identity = Hbnet.Identity.create();
            int index = i * route.size() / options.players;
            var seat = new Seat("acct_" + identity.id(),
                new Hbnet.Client(tls.fingerprint, "malefic-veil", identity, roomKey), index);
            seats.add(seat);
            var actor = initial.join(i + 1);
            check(initial.assignAccount(actor.id, seat.account), "Test account could not be seeded");
            var point = route.get(index);
            actor.x = point.x;
            actor.y = point.z;
            actor.resetWalkingPose();
            // Fixed test provisions keep a long run active. All consumption happens through NetLink.
            check(actor.survival.acquire(SurvivalCrafting.Item.CLEAN_WATER, 8, false)
                && actor.survival.acquire(SurvivalCrafting.Item.RATIONS, 5, false), "Test provisions did not fit");
            if (i == 0) actor.survival.restoreStatus(new SurvivalCrafting.Status(60, 60,
                actor.survival.status().inventory()));
        }
        HostCheckpoint.save(initial, config.directory());
    }

    private void observe(Host host, int after, Predicate<String> match, String detail) throws Exception {
        long until = System.nanoTime() + TIMEOUT_NS;
        while (System.nanoTime() < until) {
            if (host.lines().stream().skip(after).anyMatch(match)) return;
            check(host.process.isAlive(), "Host exited awaiting " + detail + "; " + tail(host.log));
            tick();
            Thread.sleep(10);
        }
        throw new AssertionError("Host did not report " + detail + "; " + tail(host.log));
    }

    private void await(BooleanSupplier observation, String detail) throws Exception {
        long until = System.nanoTime() + TIMEOUT_NS;
        while (System.nanoTime() < until) {
            tick();
            if (observation.getAsBoolean()) return;
            Thread.sleep(10);
        }
        throw new AssertionError("Timed out waiting for " + detail);
    }

    private static void drain(NetLink client) {
        // The normal game consumes these repeated snapshots/events while painting the frame.
        client.npcs.clear();
        client.structures.clear();
        client.factionResults.clear();
    }

    private void tick() {
        long now = System.nanoTime();
        for (var seat : seats) {
            var client = seat.client;
            if (client == null) continue;
            check(client.connected(), "Unexpected disconnect for seat " + seats.indexOf(seat));
            drain(client);
            var self = client.self();
            if (self == null) continue;
            check(!self.dead(), "A route participant died at " + self.x() + "," + self.y());
            if (seat.pending >= 0) {
                var expected = route.get(seat.pending);
                if (expected.matches(self.x(), self.y()) && self.level() == 0 && self.stair() == -1) {
                    seat.acknowledgements++;
                    int elapsed = (int)TimeUnit.NANOSECONDS.toMillis(now - seat.sentAt);
                    latency[Math.min(elapsed, latency.length - 1)]++;
                    samples++;
                    maxLatency = Math.max(maxLatency, elapsed);
                    seat.index = seat.pending;
                    seat.pending = -1;
                } else {
                    check(now - seat.sentAt < TimeUnit.SECONDS.toNanos(3),
                        "Unacknowledged movement " + self.walkingPose() + " → " + expected);
                }
            }
            if (seat.walking && seat.pending < 0 && now >= seat.nextMove) {
                var start = route.get(seat.index);
                seat.pending = (seat.index + 1) % route.size();
                var end = route.get(seat.pending);
                client.state(end.x, end.z, Math.atan2(end.z-start.z, end.x-start.x), 0);
                seat.sentAt = now;
                seat.nextMove = now + STEP_NS;
                seat.commands++;
            }
            if (now >= seat.nextPing) {
                client.ping();
                seat.nextPing = now + TimeUnit.SECONDS.toNanos(2);
                pings++;
            }
            for (String result; (result = client.consumeResults.poll()) != null; ) {
                check(result.equals(seat.provision + "|OK"), "Unexpected reply for a test provision: " + result);
                seat.provisionAccepted = true;
            }
            if (seat.provision != null) {
                if (seat.provisionAccepted &&
                        client.survivalInventory.getOrDefault(seat.provision, 0) == seat.provisionCount - 1) {
                    supplies++;
                    seat.provision = null;
                } else {
                    check(now - seat.provisionSent < TIMEOUT_NS, "Provision debit did not reach the client");
                }
            }
            var rpg = client.rpg();
            if (seat.walking && seat.provision == null && rpg != null && now >= seat.nextSupply
                    && (rpg.hydration() <= 60 || rpg.hunger() <= 60)) {
                seat.provision = rpg.hydration() <= 60 ? "CLEAN_WATER" : "RATIONS";
                seat.provisionCount = client.survivalInventory.getOrDefault(seat.provision, 0);
                check(seat.provisionCount > 0, "Test provisions exhausted");
                seat.provisionSent = now;
                seat.provisionAccepted = false;
                client.useSupply(seat.provision);
                seat.nextSupply = now + TimeUnit.SECONDS.toNanos(4);
            }
        }
    }

    private void paceAdmission(Host host) throws Exception {
        long start = System.nanoTime();
        long now = start;
        boolean waiting = false;
        while (true) {
            while (!host.admissions.isEmpty() && now - host.admissions.peekFirst() >= ADMISSION_WINDOW_NS)
                host.admissions.removeFirst();
            if (host.admissions.size() < ADMISSIONS_PER_WINDOW) break;
            if (!waiting) {
                System.out.println("I4 waiting for the production shared-IP TLS admission window");
                waiting = true;
            }
            check(host.process.isAlive(), "Host exited during planned admission pacing");
            tick();
            Thread.sleep(15);
            now = System.nanoTime();
        }
        if (waiting) admissionWaitNs += now - start;
        host.admissions.addLast(now);
    }

    private void connect(Host host, Seat seat, Saved expected) throws Exception {
        paceAdmission(host);
        seat.client = new NetLink(LOCAL, host.port, seat.credentials);
        var client = seat.client;
        await(() -> seat.account.equals(client.accountKey()) && client.actorMotion()
            && client.cityFloors() && client.self() != null && client.rpg() != null, "signed City A handshake");
        check(client.cityVersion == CityLayout.Version.FRONTAGE, "Wrong dedicated city layout");
        if (expected == null) {
            client.selectFaction(FACTION);
            await(() -> FACTION.name().equals(client.faction()), "live faction enrollment");
            client.choose(APPEARANCE.classId());
        }
        client.sceneReady();
        if (expected == null) {
            await(() -> client.rpg().protectionMs() > 0 && client.rpg().protectionMs() <= 6000,
                "accepted live scene");
            var before = Saved.read(client);
            client.ability();
            await(() -> client.self().cash() == before.cash + 35 && client.self().supplies() == before.supplies + 1,
                "one real Warden action on the production host");
            check(route.get(seat.index).matches(client.self().x(), client.self().y()), "Wrong seeded starting position");
        } else {
            await(() -> FACTION.name().equals(client.faction()) && expected.equals(Saved.read(client)),
                "durable faction, ground pose, and exact carried state");
        }
        seat.nextMove = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5L * seats.indexOf(seat));
        seat.nextPing = seat.nextMove;
    }

    private void roster(Host host, int count) throws Exception {
        int after = host.lines().size();
        host.request("status");
        observe(host, after, line -> line.contains(" peers=" + count + " ") && line.contains("persistent=true"),
            "the dedicated host reporting " + count + " peers");
        await(() -> seats.stream().filter(seat -> seat.client != null).allMatch(observer ->
            seats.stream().filter(actor -> actor != observer && actor.client != null).allMatch(actor -> {
                var remote = observer.client.others.get(actor.client.id);
                return remote != null && APPEARANCE.equals(remote.appearance()) && remote.motion() != null;
            })), "all peers seeing the same styled participant roster");
    }

    private void reconnect(Host host, int index) throws Exception {
        var seat = seats.get(index);
        seat.walking = false;
        await(() -> seat.pending < 0 && seat.provision == null, "the last movement and inventory action before reconnect");
        var saved = Saved.read(seat.client);
        int old = seat.client.id;
        if ((index & 1) == 0) {
            seat.disconnect();
        } else {
            try (var departing = seat.client) {
                seat.client = null;
                int after = host.lines().size();
                host.request("kick " + old);
                observe(host, after, line -> line.equals("Kicked"), "server-initiated disconnect");
                await(() -> !departing.connected(), "server-initiated socket close");
            }
        }
        await(() -> seats.stream().filter(s -> s.client != null).noneMatch(s -> s.client.others.containsKey(old)),
            "old seat leaving the shared world");
        connect(host, seat, saved);
        check(seat.client.id != old, "The server reused a disconnected network seat");
        await(() -> seats.stream().filter(s -> s != seat && s.client != null).allMatch(s -> {
            var remote = s.client.others.get(seat.client.id);
            return remote != null && APPEARANCE.equals(remote.appearance());
        }), "new seat reaching all other participants");
        seat.reconnects++;
        seat.walking = true;
    }

    private void exercise(Host host, int people, int seconds, boolean churn) throws Exception {
        long start = System.nanoTime(), nextLog = start + TimeUnit.SECONDS.toNanos(15);
        long end = start + TimeUnit.SECONDS.toNanos(seconds);
        long interval = TimeUnit.SECONDS.toNanos(Math.min(30, seconds / 3));
        long nextReconnect = start + interval;
        int nextSeat = 0;
        long before = samples;
        while (System.nanoTime() < end) {
            tick();
            long now = System.nanoTime();
            if (churn && now >= nextReconnect && nextReconnect < end) {
                reconnect(host, nextSeat++ % people);
                nextReconnect = System.nanoTime() + interval;
            }
            if (now >= nextLog) {
                roster(host, people);
                System.out.printf("I4 load progress peers=%d elapsedSeconds=%d movementAcks=%d reconnects=%d%n",
                    people, TimeUnit.NANOSECONDS.toSeconds(now-start), samples-before, nextSeat);
                nextLog = now + TimeUnit.SECONDS.toNanos(15);
            }
            Thread.sleep(10);
        }
        durationNs += System.nanoTime() - start;
        check(samples-before >= people * seconds * 2L, "Too few acknowledged active movements to count as load");
        System.out.printf("I4 load phase peers=%d requestedSeconds=%d movementAcks=%d reconnects=%d%n",
            people, seconds, samples-before, nextSeat);
        if (churn) check(nextSeat >= 2, "Sustained phase did not cover two distinct reconnects");
    }

    private void run(WorldCreationConfig config, Path tls, Path temp) throws Exception {
        List<Saved> saved;
        try (var host = new Host(config.directory(), tls, temp.resolve("initial-events"), temp.resolve("host-initial.log"))) {
            observe(host, 0, line -> line.contains("HOST_LISTENING"), "initial dedicated startup");
            int previous = 0;
            for (int count : new int[]{4, Math.min(8, options.players), Math.min(12, options.players), options.players}) {
                if (count == previous) continue;
                for (int i = previous; i < count; i++) {
                    var seat = seats.get(i);
                    connect(host, seat, null);
                    seat.walking = true;
                }
                roster(host, count);
                exercise(host, count, count == options.players ? options.seconds : 4, count == options.players);
                previous = count;
            }
            seats.forEach(seat -> seat.walking = false);
            await(() -> seats.stream().allMatch(seat -> seat.pending < 0 && seat.provision == null),
                "all final movement and inventory acknowledgements");
            check(seats.stream().allMatch(seat -> seat.commands == seat.acknowledgements)
                && seats.stream().allMatch(seat -> seat.client.roundTripMs() >= 0), "Lost a movement or ping reply");
            saved = seats.stream().map(seat -> Saved.read(seat.client)).toList();
            check(supplies >= 2 && saved.get(0).inventory.getOrDefault("CLEAN_WATER", 8) <= 7
                && saved.get(0).inventory.getOrDefault("RATIONS", 5) <= 4,
                "Live water and ration consumption did not debit the seeded carried inventory");
            int after = host.lines().size();
            host.request("save");
            observe(host, after, line -> line.equals("Saved and verified"), "durable paired checkpoint");
        } finally {
            disconnectAll();
        }
        try (var host = new Host(config.directory(), tls, temp.resolve("restart-events"), temp.resolve("host-restart.log"))) {
            observe(host, 0, line -> line.contains("HOST_LISTENING"), "cold dedicated restart");
            for (int i = 0; i < seats.size(); i++) connect(host, seats.get(i), saved.get(i));
            roster(host, options.players);
        } finally {
            disconnectAll();
        }
        long running = 0;
        int p95 = 0;
        while (p95 < latency.length - 1 && (running += latency[p95]) * 100 < samples * 95) p95++;
        System.out.printf("PASS DEDICATED_HOST_LOAD peers=%d loadPhaseSeconds=%.2f admissionWaitSeconds=%.2f " +
                "movementAcks=%d ackP95Ms=%d ackMaxMs=%d pings=%d reconnects=%d coldRestores=%d provisions=%d loopbackTLS=true%n",
            options.players, durationNs / 1e9, admissionWaitNs / 1e9, samples, p95, maxLatency, pings,
            seats.stream().mapToInt(seat -> seat.reconnects).sum(), saved.size(), supplies);
    }

    private void disconnectAll() throws IOException {
        for (var seat : seats) seat.disconnect();
    }

    private static List<String> tail(Path log) throws IOException {
        var lines = Files.readAllLines(log);
        return lines.subList(Math.max(0, lines.size() - 12), lines.size());
    }

    private static void clean(Path path) throws IOException {
        try (var files = Files.walk(path)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
        }
    }

    public static void main(String[] args) throws Exception {
        var test = new DedicatedHostLoadTest(Options.read(args));
        Path root = Files.createTempDirectory("veil-dedicated-load-");
        var config = new WorldCreationConfig("Dedicated Load " + UUID.randomUUID().toString().substring(0, 8),
            SEED, false, "multi", "normal", "normal", test.options.players, 0, CityLayout.Version.FRONTAGE);
        try {
            Path tls = root.resolve("network");
            var security = Setup.initialize(tls, null);
            char[] key = Files.readString(tls.resolve("room.secret")).toCharArray();
            try {
                config.saveNew();
                try {
                    test.fixture(config, security, key);
                    test.run(config, tls, root);
                } finally {
                    clean(config.directory());
                }
            } finally {
                Arrays.fill(key, '\0');
                test.seats.forEach(seat -> seat.credentials.clear());
            }
        } finally {
            try {
                if (test.options.evidence != null) {
                    Files.createDirectories(test.options.evidence);
                    for (String name : List.of("host-initial.log","host-restart.log")) {
                        Path log = root.resolve(name);
                        if (Files.isRegularFile(log)) Files.copy(log, test.options.evidence.resolve(name),
                            StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            } finally {
                clean(root);
            }
        }
    }
}
