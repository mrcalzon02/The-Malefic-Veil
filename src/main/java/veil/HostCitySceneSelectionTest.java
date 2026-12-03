package veil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

/** Proves selection and rollback compare against the saved world and current revision. */
public final class HostCitySceneSelectionTest {
    private static final long SEED = 20261020L;
    private static final HostCitySceneManifest.PlotKey SHOP =
        new HostCitySceneManifest.PlotKey(6, 18, "2x2_safe_barricaded-shop");

    @FunctionalInterface
    private interface Action { void run() throws IOException; }

    private static void require(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    private static void reject(Action action, String message) throws IOException {
        try {
            action.run();
            throw new AssertionError(message);
        } catch (IOException expected) {
            // The caller checks the previous file and revision after a conflict.
        }
    }

    private static boolean activateAfter(HostCitySceneSelection selection, WorldCreationConfig config,
            World baseline, CountDownLatch start) throws Exception {
        start.await();
        try {
            selection.activate(config, baseline, null);
            return true;
        } catch (IOException stale) {
            if (!stale.getMessage().contains("selection changed")) throw stale;
            return false;
        }
    }

    private static void run(WorldCreationConfig config) throws Exception {
        var baseline = new World(SEED, config.cityLayout());
        var bay = CityFacadeEdit.allowedBays(baseline, SHOP).stream()
            .filter(edit -> edit.side() == CityLayout.Side.NORTH && edit.bay() == 1)
            .findFirst().orElseThrow();
        var review = HostCitySceneManifest.prepare(config, baseline, SHOP, "1".repeat(64));
        var selection = HostCitySceneSelection.prepare(config, baseline, review, bay);
        var revisedReview = HostCitySceneManifest.prepare(config, baseline, SHOP, "2".repeat(64));
        var revised = HostCitySceneSelection.prepare(config, baseline, revisedReview, bay);
        var path = config.directory().resolve(HostCitySceneSelection.FILE_NAME);

        require(HostCitySceneSelection.load(config) == null, "Fresh world has a selection");
        require(!selection.revision().equals(revised.revision()), "Receipt ignored editor provenance");
        require(HostCitySceneSelection.read(selection.encode()).equals(selection), "Receipt did not round trip");
        String v1 = "malefic-city-a-selection-v1\nmanifest="
            + Base64.getEncoder().encodeToString(review.encode())
            + "\nlevel=1\nside=NORTH\nbay=1\nexpected=city-wall-a-7\nreplacement=city-wall-b-7\n";
        require(Arrays.equals(v1.getBytes(StandardCharsets.US_ASCII), selection.encode()),
            "Existing facade receipt changed its canonical representation");
        selection.validate(config.worldId(), baseline);
        reject(() -> selection.validate(UUID.randomUUID(), baseline), "Remote accepted wrong world identity");
        reject(() -> HostCitySceneSelection.read(new byte[HostCitySceneSelection.MAX_BYTES + 1]),
            "Accepted oversized receipt");
        String printed = new String(selection.encode(), StandardCharsets.US_ASCII);
        reject(() -> HostCitySceneSelection.read(printed.replace("\nbay=1", "\nbay=01")
            .getBytes(StandardCharsets.US_ASCII)), "Accepted noncanonical bay");
        reject(() -> HostCitySceneSelection.read((printed + "side=NORTH\n")
            .getBytes(StandardCharsets.US_ASCII)), "Accepted trailing field");
        var badRecipe = new HostCitySceneManifest(review.worldId(), review.seed(), review.layout(), SHOP,
            review.editorRevision(), "3".repeat(64));
        reject(() -> HostCitySceneSelection.prepare(config, baseline, badRecipe, bay),
            "Accepted a changed host recipe");

        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var first = pool.submit(() -> activateAfter(selection, config, baseline, start));
            var second = pool.submit(() -> activateAfter(revised, config, baseline, start));
            start.countDown();
            require(first.get() != second.get(), "Competing initial revisions did not select exactly one file");
        } finally {
            pool.shutdownNow();
        }
        var winner = HostCitySceneSelection.load(config);
        var other = winner.equals(selection) ? revised : selection;
        byte[] previous = Files.readAllBytes(path);
        reject(() -> other.activate(config, baseline, null), "A stale writer replaced the selected scene");
        reject(() -> HostCitySceneSelection.clear(config, other.revision()), "A stale rollback cleared the scene");
        require(Arrays.equals(previous, Files.readAllBytes(path)), "A rejected change rewrote the receipt");

        other.activate(config, baseline, winner.revision());
        require(HostCitySceneSelection.load(config).equals(other), "Restart read a different scene revision");

        CityOpeningEdit opening = CityOpeningEdit.approved(baseline, SHOP).orElseThrow();
        var widened = HostCitySceneSelection.prepare(config, baseline, review, opening);
        var reopened = HostCitySceneSelection.read(widened.encode());
        require(reopened.equals(widened) && widened.resultRevision() != null, "Opening receipt omitted its result");
        require(widened.revision().equals(reopened.revision()), "Opening receipt lost its canonical revision");
        var resolved = reopened.resolve(config, baseline);
        require(!baseline.canWalk(41.5, 119.5) && resolved.canWalk(41.5, 119.5),
            "Receipt did not resolve the new passage");
        require(!resolved.canWalk(39.5, 119.5), "Receipt removed the west jamb");
        var forged = new HostCitySceneSelection(review, opening, "0".repeat(64));
        reject(() -> HostCitySceneSelection.read(forged.encode()).resolve(config, baseline),
            "Canonical receipt with forged result was applied");
        String v2 = new String(widened.encode(), StandardCharsets.US_ASCII);
        reject(() -> HostCitySceneSelection.read(v2.replace("south-door-east-one-metre", "clear-frontage")
            .getBytes(StandardCharsets.US_ASCII)), "Unsupported opening operation was accepted");
        widened.activate(config, baseline, other.revision());
        var afterRestart = HostCitySceneSelection.load(config);
        require(afterRestart.equals(widened)
            && afterRestart.resolve(config, baseline).canWalk(41.5, 119.5), "Restart lost the approved opening");
        reject(() -> HostCitySceneSelection.clear(config, other.revision()), "Old facade revision cleared new opening");
        try (var lease = CityOpeningHostLease.acquire(config.directory())) {
            reject(() -> HostCitySceneSelection.clear(config, widened.revision()), "Active host allowed doorway reseal");
        }

        var active = new ArenaSystems(afterRestart.resolve(config, baseline), config.hardcore());
        require(active.vehicles.restore(0, 41.25, 119.5, Math.PI / 2, 47, 130),
            "Test truck did not fit within the widened side of the doorway");
        HostCheckpoint.save(active, config.directory());
        byte[] pointer = Files.readAllBytes(config.directory().resolve("host-ledger.current"));
        reject(() -> HostCitySceneSelection.clear(config, widened.revision()), "Reseal stranded a saved truck");
        reject(() -> other.activate(config, baseline, widened.revision()), "Facade selection stranded a saved truck");
        require(HostCitySceneSelection.load(config).equals(widened)
                && Arrays.equals(pointer, Files.readAllBytes(config.directory().resolve("host-ledger.current"))),
            "Denied reseal changed the selected scene or host ledger");
        require(active.vehicles.restore(0, 41.5, 122.5, Math.PI / 2, 47, 130),
            "Test truck could not move clear of the shop");
        HostCheckpoint.save(active, config.directory());
        HostCitySceneSelection.clear(config, widened.revision());
        require(HostCitySceneSelection.load(config) == null, "Rollback left a selected scene behind");
        Files.writeString(path, "broken selection", StandardCharsets.US_ASCII);
        reject(() -> HostCitySceneSelection.load(config), "Corrupt receipt silently starts the seeded world");
    }

    public static void main(String[] args) throws Exception {
        var config = new WorldCreationConfig("City selection test " + UUID.randomUUID().toString().substring(0, 8),
            SEED, false, "multi", "normal", "normal", 2, 0, CityLayout.Version.FRONTAGE);
        config.saveNew();
        try {
            run(config);
        } finally {
            try (var paths = Files.walk(config.directory())) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("PASS HostCitySceneSelectionTest: v1 stability, v2 derived opening, concurrent activation, stale rejection, restart and rollback");
    }
}
