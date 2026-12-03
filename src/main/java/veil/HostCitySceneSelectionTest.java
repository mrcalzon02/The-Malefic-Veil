package veil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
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
        HostCitySceneSelection.clear(config, other.revision());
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
        System.out.println("PASS HostCitySceneSelectionTest: canonical receipt, concurrent activation, stale rejection, restart and rollback");
    }
}
