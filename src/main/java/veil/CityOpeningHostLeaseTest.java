package veil;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Drives the persistent site guard through real host startup, close, and failed bind. */
public final class CityOpeningHostLeaseTest {
    private static final long SEED = 20261020L;

    @FunctionalInterface
    private interface IoAction {
        void run() throws IOException;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void expectBusy(IoAction action) throws IOException {
        try {
            action.run();
            throw new AssertionError("Duplicate owner acquired the City A site");
        } catch (IOException busy) {
            if (!busy.getMessage().contains("Stop the current host")) throw busy;
        }
    }

    private static WorldCreationConfig config(long seed, CityLayout.Version layout) {
        return new WorldCreationConfig("City opening lease " + UUID.randomUUID().toString().substring(0, 10),
            seed, false, "solo", "normal", "normal", 1, 0, layout);
    }

    private static LanServer start(WorldCreationConfig config, int port) throws IOException {
        return new LanServer(port, config.seed(), config.directory(), config.hardcore(), HostAiSettings.defaults());
    }

    private static void verifyAnotherProcessIsBlocked(Path directory) throws Exception {
        String java = ProcessHandle.current().info().command().orElseThrow();
        var process = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
            CityOpeningHostLeaseTest.class.getName(), directory.toString()).inheritIO().start();
        try {
            require(process.waitFor(12, TimeUnit.SECONDS), "Lock contender blocked instead of returning busy");
            require(process.exitValue() == 0, "A different JVM was not rejected by the host lease");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1) {
            expectBusy(() -> {
                try (var unexpected = CityOpeningHostLease.acquire(Path.of(args[0]))) { }
            });
            return;
        }
        var config = config(SEED, CityLayout.Version.FRONTAGE);
        config.saveNew();
        Path directory = config.directory();
        Path lockFile = directory.resolve(CityOpeningHostLease.FILE_NAME);
        try {
            try (var host = start(config, 0)) {
                require(host.citySceneRevision() == null && Files.isRegularFile(lockFile),
                    "The reference host needs its lease even with the seeded facade");
                expectBusy(() -> {
                    try (var unexpected = start(config, 0)) { }
                });
                verifyAnotherProcessIsBlocked(directory);
            }
            require(Files.isRegularFile(lockFile) && Files.isRegularFile(directory.resolve("host-ledger.current")),
                "Host close did not complete its durable save and leave the lock file");
            try (var occupied = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                try (var unexpected = start(config, occupied.getLocalPort())) {
                    throw new AssertionError("The test port should already be occupied");
                } catch (BindException expected) {
                    // Initialization acquired the lease before the listener tried to bind.
                }
            }
            try (var restarted = start(config, 0)) {
                require(restarted.port() > 0, "Host did not reopen after failed construction");
            }
            try (var offline = CityOpeningHostLease.acquire(directory)) {
                expectBusy(() -> {
                    try (var unexpected = start(config, 0)) { }
                });
            }
            Path legacy = directory.resolve("default-server-data");
            try (var host = new LanServer(0, SEED + 1, legacy, false, HostAiSettings.defaults())) {
                require(Files.isRegularFile(legacy.resolve(CityOpeningHostLease.FILE_NAME)),
                    "The unnamed dedicated world did not acquire the shared lease");
                expectBusy(() -> {
                    try (var unexpected = new LanServer(0, SEED + 1, legacy,
                            false, HostAiSettings.defaults())) { }
                });
                verifyAnotherProcessIsBlocked(legacy);
            }
            System.out.println("PASS CITY_OPENING_HOST_LEASE named and default dedicated worlds, cross-process contention, final save, failed startup and offline lease");
        } finally {
            // Only this unique fixture created by saveNew is eligible for cleanup.
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
