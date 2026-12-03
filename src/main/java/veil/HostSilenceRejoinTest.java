package veil;

import hbnet.Hbnet;
import hbnet.Setup;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Bounds receive silence and verifies two cold rejoins through the signed game transport. */
public final class HostSilenceRejoinTest {
    private static final String LOOPBACK = "127.0.0.1";
    private static final long SEED = 20261020L;
    private static final long QUIET_WINDOW_MS = 13_000L;
    private static final long MIN_IDLE_MS = 8_000L;
    private static final long MAX_IDLE_MS = 12_000L;

    private record Account(String key, int cash, int supplies) {
        static Account read(NetLink client) {
            var state = client.self();
            return new Account(client.accountKey(), state.cash(), state.supplies());
        }
    }

    private static final class Relay implements AutoCloseable {
        private final ServerSocket address = new ServerSocket(0, 1, InetAddress.getByName(LOOPBACK));
        private volatile boolean blackout;
        private volatile IOException failure;
        private volatile Socket playerSocket, hostSocket;
        private final Thread down;

        Relay(int hostPort) throws IOException {
            down = new Thread(() -> {
                try (Socket player = address.accept(); Socket server = new Socket(LOOPBACK, hostPort)) {
                    playerSocket = player;
                    hostSocket = server;
                    var up = new Thread(() -> {
                        try { pump(player, server, false); }
                        catch (IOException ignored) { /* socket closure may end the opposing direction */ }
                    }, "probe-upstream");
                    up.setDaemon(true);
                    up.start();
                    pump(server, player, true);
                } catch (IOException error) {
                    if (!address.isClosed()) failure = error;
                }
            }, "probe-downstream");
            down.setDaemon(true);
            down.start();
        }

        private void pump(Socket from, Socket to, boolean downstream) throws IOException {
            var read = from.getInputStream();
            var write = to.getOutputStream();
            byte[] buffer = new byte[4096];
            for (int count; (count = read.read(buffer)) >= 0;) {
                if (!downstream || !blackout) {
                    write.write(buffer, 0, count);
                    write.flush();
                }
            }
            to.shutdownOutput();
        }

        int port() { return address.getLocalPort(); }
        void cutHostTraffic() { blackout = true; }

        @Override public void close() throws Exception {
            address.close();
            if (playerSocket != null) playerSocket.close();
            if (hostSocket != null) hostSocket.close();
            down.join(2000);
            require(!down.isAlive(), "relay did not release its sockets");
        }
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }

    private static void until(BooleanSupplier ready, String detail) throws InterruptedException {
        long deadline = System.nanoTime() + 6_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (ready.getAsBoolean()) return;
            Thread.sleep(10);
        }
        throw new AssertionError(detail);
    }

    private static void clean(Path fixture) throws IOException {
        if (!Files.isDirectory(fixture)) return;
        try (var files = Files.walk(fixture)) {
            for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    private static Account earnSupplies(NetLink client) throws InterruptedException {
        until(() -> client.accountKey() != null && client.self() != null, "signed account did not join");
        client.selectFaction(CharacterRoster.Faction.THE_UNRAVELED);
        until(() -> CharacterRoster.Faction.THE_UNRAVELED.name().equals(client.faction()), "faction did not join");
        client.sceneReady();
        client.choose(0);
        until(() -> client.rpg() != null && client.rpg().protectionMs() > 0, "live scene was not acknowledged");
        Account starting = Account.read(client);
        client.ability();
        until(() -> client.self().cash() == starting.cash + 35 && client.self().supplies() == starting.supplies + 1,
            "normal Warden action did not reach the host");
        return Account.read(client);
    }

    private static void verifyHealthyQuietClient(NetLink client) throws InterruptedException {
        long until = System.nanoTime() + QUIET_WINDOW_MS * 1_000_000L;
        var initialSnapshot = client.self();
        while (System.nanoTime() < until) {
            require(client.connected(), "healthy, quiet client disconnected while receiving live snapshots");
            client.npcs.clear();
            Thread.sleep(15);
        }
        require(client.connected() && client.self() != initialSnapshot,
            "healthy quiet test did not keep receiving world updates");
        System.out.println("HEALTHY_QUIET_CONNECTED quietMs=" + QUIET_WINDOW_MS);
    }

    private static void verifyRejoined(NetLink client, Account account) throws InterruptedException {
        until(() -> client.accountKey() != null && client.self() != null && account.equals(Account.read(client)),
            "cold rejoin lost the signed account or earned state");
        client.sceneReady();
        verifyHeartbeat(client);
    }

    private static void verifyHeartbeat(NetLink client) throws InterruptedException {
        client.ping();
        until(() -> client.roundTripMs() >= 0, "live heartbeat did not arrive");
    }

    private static long disconnectWhileSilent(NetLink client, Relay relay) throws Exception {
        long lastRtt = client.roundTripMs();
        long started = System.nanoTime();
        relay.cutHostTraffic();
        for (int second = 0; second < QUIET_WINDOW_MS / 1000 && client.connected(); second++) {
            client.ping();
            Thread.sleep(1000);
        }
        long elapsed = (System.nanoTime() - started) / 1_000_000L;
        require(relay.failure == null, "relay failed instead of holding the silent TCP connection: " + relay.failure);
        require(!client.connected(), "After " + elapsed + " ms of host silence the shipped client still reports connected; "
            + "last RTT=" + lastRtt + " ms, stale RTT=" + client.roundTripMs() + " ms");
        require(elapsed >= MIN_IDLE_MS && elapsed <= MAX_IDLE_MS,
            "timeout took " + elapsed + " ms rather than a bounded idle interval");
        client.close();
        require(!client.connected(), "Closing the timed-out client left it connected");
        return elapsed;
    }

    private static void exercise(WorldCreationConfig world, Hbnet.Server tls, Hbnet.Client installation) throws Exception {
        Account account;
        long firstTimeout, secondTimeout;
        try (var host = new LanServer(0, SEED, world.directory(), false, HostAiSettings.defaults(), tls);
             var relay = new Relay(host.port());
             var client = new NetLink(LOOPBACK, relay.port(), installation)) {
            account = earnSupplies(client);
            verifyHealthyQuietClient(client);
            verifyHeartbeat(client);
            firstTimeout = disconnectWhileSilent(client, relay);
            host.saveNow();
        }
        try (var host = new LanServer(0, SEED, world.directory(), false, HostAiSettings.defaults(), tls);
             var relay = new Relay(host.port());
             var client = new NetLink(LOOPBACK, relay.port(), installation)) {
            verifyRejoined(client, account);
            secondTimeout = disconnectWhileSilent(client, relay);
            host.saveNow();
        }
        try (var host = new LanServer(0, SEED, world.directory(), false, HostAiSettings.defaults(), tls);
             var client = new NetLink(LOOPBACK, host.port(), installation)) {
            verifyRejoined(client, account);
        }
        System.out.printf("PASS HOST_SILENCE_REJOIN healthyQuietMs=%d timeoutMs=%d,%d coldRejoins=2 "
                + "earnedCash=%d supplies=%d signedTLS=true%n", QUIET_WINDOW_MS, firstTimeout, secondTimeout,
            account.cash, account.supplies);
    }

    public static void main(String[] args) throws Exception {
        Path network = Files.createTempDirectory("veil-host-silence-");
        var world = new WorldCreationConfig("Host Silence " + UUID.randomUUID().toString().substring(0, 8),
            SEED, false, "multi", "normal", "normal", 2, 0, CityLayout.Version.FRONTAGE);
        try {
            var tls = Setup.initialize(network, null);
            char[] roomKey = Files.readString(network.resolve("room.secret")).toCharArray();
            var installation = new Hbnet.Client(tls.fingerprint, "malefic-veil", Hbnet.Identity.create(), roomKey);
            try {
                world.saveNew();
                exercise(world, tls, installation);
            } finally {
                clean(world.directory());
                installation.clear();
                Arrays.fill(roomKey, '\0');
            }
        } finally {
            clean(network);
        }
    }
}
