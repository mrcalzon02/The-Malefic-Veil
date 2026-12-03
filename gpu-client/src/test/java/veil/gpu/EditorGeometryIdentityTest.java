package veil.gpu;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import veil.CityLayout;
import veil.CityParcelFit;
import veil.HostCitySceneManifest;
import veil.HostCitySceneSelection;
import veil.World;
import veil.WorldCreationConfig;

/** Real repository adapter test. No GL context, live world or installed editor files. */
public final class EditorGeometryIdentityTest {
    private static final long SEED = 20261020L;
    private static final String MODEL = "detail-bench";

    private static void check(boolean actual, String message) {
        if (!actual) throw new AssertionError(message);
    }

    @FunctionalInterface
    private interface IoAction { void run() throws IOException; }

    private static void rejects(IoAction action, String reason) throws IOException {
        try {
            action.run();
            throw new AssertionError(reason);
        } catch (IOException expected) {
            // Failure is expected. Callers check the unchanged document afterward.
        }
    }

    private static WorldCreationConfig named(String name, CityLayout.Version layout) {
        return new WorldCreationConfig(name, SEED, false, "solo", "normal", "normal", 1, 0, layout);
    }

    private static void assertDistinct(MaleficEditorProject first, MaleficEditorProject other) {
        check(!first.documentPath().equals(other.documentPath()), "Two saved worlds share a geometry path");
        check(!first.id().equals(other.id()), "Two saved worlds share an editor identity");
        check(!first.geometryRevision().equals(other.geometryRevision()), "Geometry revision omitted world provenance");
    }

    private static byte[] fixture(String model) {
        return ("format=1\nseed=" + SEED + "\ncount=1\nnext=2\n"
            + "prop.0.id=edit-1\nprop.0.model=" + model + "\nprop.0.x=4.0\nprop.0.z=5.0\n"
            + "prop.0.yaw=0.0\nprop.0.scale=1.0\nprop.0.elevation=0.0\n")
            .getBytes(StandardCharsets.UTF_8);
    }

    private static void testReopenAndRevisions(World legacy, World frontage) throws Exception {
        WorldCreationConfig first = named("Legacy docks", CityLayout.Version.LEGACY);
        WorldCreationConfig second = named("Frontage docks", CityLayout.Version.FRONTAGE);
        WorldCreationConfig third = named("Another frontage", CityLayout.Version.FRONTAGE);
        MaleficEditorProject left = new MaleficEditorProject(legacy, first);
        MaleficEditorProject right = new MaleficEditorProject(frontage, second);
        MaleficEditorProject neighbor = new MaleficEditorProject(frontage, third);
        assertDistinct(left, right);
        assertDistinct(right, neighbor);
        rejects(() -> new MaleficEditorProject(legacy, second), "Loaded layout mismatch");
        String empty = left.geometryRevision();
        var added = left.add(MODEL, 4, 7, 0, 1, 0);
        rejects(() -> left.saveGeometry(empty), "Saved a stale UI revision");
        check(!Files.exists(left.documentPath()), "Stale UI write created geometry");
        left.save();
        right.add(MODEL, 8, 9, 0, 1, 0);
        right.save();
        check(neighbor.placements().isEmpty(), "Same-layout neighbor inherited geometry");
        MaleficEditorProject reopened = new MaleficEditorProject(legacy, first);
        check(reopened.geometryRevision().equals(left.geometryRevision()), "Reopen changed a stable revision");
        check(reopened.get(added.id()).x() == 4, "Reopened the wrong same-seed world");
        check(new MaleficEditorProject(frontage, second).get("edit-1").x() == 8, "Right world lost its geometry");

        left.transform(added.id(), 10, 7, 0, 1, 0);
        left.save();
        byte[] committed = Files.readAllBytes(left.documentPath());
        reopened.transform(added.id(), 11, 7, 0, 1, 0);
        rejects(reopened::save, "Stale editor overwrote committed geometry");
        check(Arrays.equals(committed, Files.readAllBytes(left.documentPath())), "Failed stale save changed disk bytes");
        reopened.load();
        check(reopened.get(added.id()).x() == 10, "Reload did not pick up the latest committed scene");
        reopened.transform(added.id(), 12, 7, 0, 1, 0);
        reopened.save();
        check(new MaleficEditorProject(legacy, first).get(added.id()).x() == 12, "Cannot re-edit after reload");
    }

    private static void testLegacyImport(World world) throws Exception {
        WorldCreationConfig settings = named("Original docks", CityLayout.Version.LEGACY);
        MaleficEditorProject project = new MaleficEditorProject(world, settings);
        Path source = project.legacyGeometryPath();
        Files.createDirectories(source.getParent());
        byte[] original = fixture(MODEL);
        Files.write(source, original);
        project.load();
        check(project.placements().isEmpty(), "Seed-only v1 geometry leaked into a named world");
        check(project.canImportLegacyGeometry(), "Existing v1 source wasn't offered for explicit import");
        Path water = project.waterDocumentPath();
        check(project.importLegacyGeometry() == 1, "Explicit import did not return the actual object count");
        check(project.get("edit-1").x() == 4, "Explicit import lost placement");
        check(Arrays.equals(original, Files.readAllBytes(source)), "Import rewrote the original v1 file");
        check(!Files.exists(water), "Geometry import wrote water");
        check(new MaleficEditorProject(world, settings).get("edit-1").z() == 5, "Imported file failed to reopen");
        rejects(project::importLegacyGeometry, "Legacy import replaced an existing document");

        MaleficEditorProject invalid = new MaleficEditorProject(world, named("Empty docks", CityLayout.Version.LEGACY));
        Files.write(source, fixture("missing-fixture"));
        rejects(invalid::importLegacyGeometry, "Legacy import accepted an unknown asset");
        check(invalid.placements().isEmpty() && !Files.exists(invalid.documentPath()),
              "Rejected import partially wrote geometry");
    }

    private static void testPlotReviewExport(World frontage, Path scratch) throws Exception {
        var settings = named("Review docks", CityLayout.Version.FRONTAGE);
        var project = new MaleficEditorProject(frontage, settings);
        var plot = project.reviewablePlots().stream().findFirst().orElseThrow();
        var added = project.add(MODEL, 4, 7, 0, 1, 0);
        rejects(() -> project.preparePlotReview(plot), "Prepared a review of unsaved geometry");
        project.save();
        var review = project.preparePlotReview(plot);
        Path bundle = scratch.resolve("seeded-plot.city-review.zip");
        project.exportPlotReview(bundle, review);
        var reopened = CitySceneReviewBundle.read(bundle);
        check(reopened.manifest().equals(review), "Review manifest failed local readback");
        check(Arrays.equals(reopened.geometryDocument(), Files.readAllBytes(project.documentPath())),
            "Review bundle exported different geometry than the saved document");
        review.validate(settings, frontage, project.geometryRevision());
        byte[] reviewed = Files.readAllBytes(bundle);
        project.transform(added.id(), 5, 7, 0, 1, 0);
        rejects(() -> project.exportPlotReview(bundle, review), "Exported an unsaved revision");
        project.save();
        rejects(() -> project.exportPlotReview(bundle, review), "Exported from a stale review selection");
        check(Arrays.equals(reviewed, Files.readAllBytes(bundle)), "Rejected review replaced the artifact");
        System.out.println("PASS EDITOR_CITY_REVIEW_EXPORT saved document, exact seeded plot, stale selection refused");
    }

    private static void testFacadeReviewActivation(World frontage, Path scratch) throws Exception {
        var settings = named("Facade test " + UUID.randomUUID().toString().substring(0, 18),
            CityLayout.Version.FRONTAGE);
        settings.saveNew();
        try {
            var project = new MaleficEditorProject(frontage, settings);
            var knownShop = new HostCitySceneManifest.PlotKey(6, 18, "2x2_safe_barricaded-shop");
            var bay = project.facadeBays(knownShop).stream()
                .filter(edit -> edit.side() == CityLayout.Side.NORTH && edit.bay() == 1)
                .findFirst().orElseThrow();
            var original = List.copyOf(frontage.urbanProps);
            var decoration = project.add(MODEL, 4, 7, 0, 1, 0);
            rejects(() -> project.prepareFacadeReview(bay), "Reviewed unsaved facade document");
            project.save();
            var review = project.prepareFacadeReview(bay);
            Path archive = scratch.resolve("selected-facade.city-review.zip");
            project.exportFacadeReview(archive, review);
            byte[] archived = Files.readAllBytes(archive);
            check(Arrays.equals(Files.readAllBytes(project.documentPath()),
                CitySceneReviewBundle.read(archive).geometryDocument()), "Facade changed exact saved bytes");
            check(project.readFacadeReview(archive).equals(review), "Review lost its actual facade choice");

            Path plain = scratch.resolve("plot-without-facade.city-review.zip");
            project.exportPlotReview(plain, project.preparePlotReview(knownShop));
            rejects(() -> project.readFacadeReview(plain), "Ordinary plot review could be activated as facade");
            rejects(() -> project.activateFacadeReview(archive, "0".repeat(64), null),
                "Changed review was accepted after confirmation");
            rejects(() -> project.activateFacadeReview(archive, review.revision(), "0".repeat(64)),
                "Changed host selection was accepted after confirmation");
            check(!Files.exists(project.facadeSelectionPath()), "Export or rejected activation selected a facade");

            var other = new MaleficEditorProject(frontage, named("Another facade", CityLayout.Version.FRONTAGE));
            other.add(MODEL, 4, 7, 0, 1, 0);
            other.save();
            rejects(() -> other.readFacadeReview(archive), "Same-seed world accepted a different editor's review");

            project.activateFacadeReview(archive, review.revision(), null);
            check(project.activeFacadeSelection().equals(review), "Activated facade was not persisted");
            check(Arrays.equals(review.encode(), Files.readAllBytes(project.facadeSelectionPath())),
                "Selected facade bytes differed from the checked review");
            rejects(() -> project.activateFacadeReview(archive, review.revision(), null),
                "Stale initial activation replaced an existing selection");

            project.transform(decoration.id(), 6, 7, 0, 1, 0);
            rejects(() -> project.readFacadeReview(archive), "Dirty geometry reused an old facade review");
            project.save();
            rejects(() -> project.activateFacadeReview(archive, review.revision(), review.revision()),
                "Saved later geometry reused an old facade review");
            rejects(() -> project.clearFacadeSelection("0".repeat(64)),
                "Stale clear removed the active facade");
            check(project.activeFacadeSelection().equals(review), "Stale operation changed the selection");
            project.clearFacadeSelection(review.revision());
            check(project.activeFacadeSelection() == null, "Reset did not restore seeded facade selection");
            check(Arrays.equals(archived, Files.readAllBytes(archive)), "Activation or reset changed review ZIP");
            check(frontage.urbanProps.equals(original), "Editor had an unexpected live world effect");
            System.out.println("PASS EDITOR_FACADE_REVIEW exact bay, reviewed bytes, stale confirmation and reset");
        } finally {
            // Only the unique fixture created by saveNew is eligible for this cleanup.
            try (var paths = Files.walk(settings.directory())) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void testDoorwayReviewActivation(World frontage, Path scratch) throws Exception {
        var settings = named("Doorway test " + UUID.randomUUID().toString().substring(0, 16),
            CityLayout.Version.FRONTAGE);
        settings.saveNew();
        try {
            var project = new MaleficEditorProject(frontage, settings);
            var shop = new HostCitySceneManifest.PlotKey(6, 18, "2x2_safe_barricaded-shop");
            var opening = project.southDoorway(shop).orElseThrow();
            check(project.reviewablePlots().stream().filter(plot -> !plot.equals(shop))
                .noneMatch(plot -> project.southDoorway(plot).isPresent()),
                "An unrelated plot offered the opening");
            project.add(MODEL, 4, 7, 0, 1, 0);
            rejects(() -> project.prepareOpeningReview(opening), "Reviewed unsaved doorway document");
            project.save();

            var facade = project.prepareFacadeReview(project.facadeBays(shop).get(0));
            Path facadeArchive = scratch.resolve("previous-facade.city-review.zip");
            project.exportFacadeReview(facadeArchive, facade);
            project.activateFacadeReview(facadeArchive, facade.revision(), null);
            check(project.activeFacadeSelection().equals(facade) && facade.resultRevision() == null,
                "Original facade selection changed format");

            var review = project.prepareOpeningReview(opening);
            Path archive = scratch.resolve("selected-doorway.city-review.zip");
            project.exportFacadeReview(archive, review);
            byte[] archived = Files.readAllBytes(archive);
            var reopened = new MaleficEditorProject(frontage, settings);
            var bundle = CitySceneReviewBundle.read(archive);
            check(review.equals(bundle.selection()) && review.equals(reopened.readFacadeReview(archive)),
                "Doorway review lost its selected edit or result");
            check(bundle.selection().edit().equals(opening) && bundle.selection().resultRevision() != null,
                "Doorway review omitted its typed selection");
            check(Arrays.equals(bundle.geometryDocument(), Files.readAllBytes(reopened.documentPath())),
                "Doorway review changed the exact saved geometry");
            rejects(() -> reopened.activateFacadeReview(archive, review.revision(), null),
                "Doorway selection ignored a previously selected facade");
            rejects(() -> reopened.activateFacadeReview(archive, facade.revision(), facade.revision()),
                "Doorway selection ignored the confirmed review revision");
            check(reopened.activeFacadeSelection().equals(facade), "Rejected doorway replaced the facade");
            reopened.activateFacadeReview(archive, review.revision(), facade.revision());
            check(Arrays.equals(review.encode(), Files.readAllBytes(reopened.facadeSelectionPath())),
                "Selected doorway bytes differ from the checked review");

            var installed = HostCitySceneSelection.load(settings);
            check(review.equals(installed), "A new host did not read the selected doorway");
            var reopenedWorld = installed.resolve(settings, new World(SEED, CityLayout.Version.FRONTAGE));
            check(reopenedWorld.canWalk(41.5, 119.5) && reopenedWorld.lineClear(41.5, 120.5, 41.5, 118.5),
                "Reviewed doorway did not open the new passage and line of sight");
            check(!reopenedWorld.canWalk(39.5, 119.5) && !frontage.canWalk(41.5, 119.5),
                "Review removed the west jamb or mutated the live editor world");
            rejects(() -> reopened.clearFacadeSelection(facade.revision()),
                "Prior facade revision could remove the doorway");
            var pair = reopened.prepareParcelFitReview();
            check(pair.edit().equals(new CityParcelFit(true)) && pair.resultRevision() != null,
                "Fitting the two parcels lost the approved south opening");
            Path fitArchive = scratch.resolve("fitted-parcels.city-review.zip");
            reopened.exportFacadeReview(fitArchive, pair);
            var checkedFit = CitySceneReviewBundle.read(fitArchive);
            check(checkedFit.selection().equals(pair) && Arrays.equals(checkedFit.geometryDocument(),
                Files.readAllBytes(reopened.documentPath())), "Paired fit lost its typed operation or saved geometry");
            rejects(() -> reopened.activateFacadeReview(fitArchive, pair.revision(), facade.revision()),
                "Stale activation selected a fitted pair");
            reopened.activateFacadeReview(fitArchive, pair.revision(), installed.revision());
            var hostFit = HostCitySceneSelection.load(settings);
            var fittedWorld = hostFit.resolve(settings, frontage);
            check(hostFit.equals(pair) && fittedWorld.canWalk(41.5, 119.5)
                    && fittedWorld.lineClear(41.5, 120.5, 41.5, 118.5)
                    && !fittedWorld.canWalk(39.5, 119.5),
                "Fitted pair changed the verified opening or west jamb");
            reopened.transform("edit-1", 5, 7, 0, 1, 0);
            rejects(() -> reopened.readFacadeReview(fitArchive), "Unsaved geometry reused a fitted review");
            reopened.save();
            rejects(() -> reopened.activateFacadeReview(fitArchive, pair.revision(), pair.revision()),
                "A fresh geometry revision reused an old fitted review");
            reopened.clearFacadeSelection(hostFit.revision());
            check(HostCitySceneSelection.load(settings) == null, "Rollback left a fitted pair selected");
            check(!reopened.prepareParcelFitReview().widensSouthDoor(), "A seeded world offered a hidden widening");
            check(Arrays.equals(archived, Files.readAllBytes(archive)), "Activation or reset changed the review ZIP");
            System.out.println("PASS EDITOR_DOORWAY_REVIEW exact ZIP, replaces facade, restart passage and reset");
            System.out.println("PASS EDITOR_PARCEL_FIT_REVIEW both parcels, exact saved bytes and widened-door continuity");
        } finally {
            // Only the unique fixture created by saveNew is eligible for this cleanup.
            try (var paths = Files.walk(settings.directory())) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void testCompetingFirstSave(World world) throws Exception {
        WorldCreationConfig config = named("Race docks", CityLayout.Version.LEGACY);
        MaleficEditorProject left = new MaleficEditorProject(world, config);
        MaleficEditorProject right = new MaleficEditorProject(world, config);
        left.add(MODEL, 14, 10, 0, 1, 0);
        right.add(MODEL, 15, 10, 0, 1, 0);
        CountDownLatch go = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var l = pool.submit(attempt(left, go));
            var r = pool.submit(attempt(right, go));
            go.countDown();
            boolean leftWon = l.get();
            check(leftWon != r.get(), "Competing first saves must have exactly one winner");
            var reopened = new MaleficEditorProject(world, config);
            check(reopened.get("edit-1").x() == (leftWon ? 14 : 15), "Losing first writer changed the result");
        } finally {
            pool.shutdownNow();
        }
    }

    private static Callable<Boolean> attempt(MaleficEditorProject project, CountDownLatch go) {
        return () -> {
            go.await();
            try {
                project.save();
                return true;
            } catch (IOException stale) {
                return false;
            }
        };
    }

    public static void main(String[] args) throws Exception {
        String previous = System.getProperty("veil.editor.dir");
        Path scratch = Files.createTempDirectory("veil-editor-geometry-i1-");
        System.setProperty("veil.editor.dir", scratch.toString());
        try {
            World legacy = new World(SEED, CityLayout.Version.LEGACY);
            World frontage = new World(SEED, CityLayout.Version.FRONTAGE);
            testReopenAndRevisions(legacy, frontage);
            testLegacyImport(legacy);
            testCompetingFirstSave(legacy);
            testPlotReviewExport(frontage, scratch);
            testFacadeReviewActivation(frontage, scratch);
            testDoorwayReviewActivation(frontage, scratch);
            System.out.println("PASS EDITOR_GEOMETRY_IDENTITY same-seed isolation, explicit import, stale revisions and competing saves");
        } finally {
            if (previous == null) System.clearProperty("veil.editor.dir");
            else System.setProperty("veil.editor.dir", previous);
            try (var paths = Files.walk(scratch)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
