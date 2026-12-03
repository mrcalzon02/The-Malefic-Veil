package veil.gpu;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import veil.CityFacadeEdit;
import veil.CityLayout;
import veil.HostCitySceneManifest;
import veil.HostCitySceneSelection;
import veil.World;
import veil.WorldCreationConfig;

/** Canonical local review export, with no live editor state or graphics context required. */
public final class CitySceneReviewBundleTest {
    private static final long SEED = 20261020;
    private static final UUID WORLD = UUID.fromString("800458f8-bca7-4c8b-b265-0dc21eb819fa");
    private static final CityLayout.Version LAYOUT = CityLayout.Version.FRONTAGE;
    private static final HostCitySceneManifest.PlotKey SHOP =
        new HostCitySceneManifest.PlotKey(6, 18, "2x2_safe_barricaded-shop");

    @FunctionalInterface private interface Attempt { void run() throws IOException; }

    private static void require(boolean flag, String message) {
        if (!flag) throw new AssertionError(message);
    }

    private static void reject(String message, Attempt action) {
        try {
            action.run();
            throw new AssertionError("Accepted invalid bundle: " + message);
        } catch (IOException expected) {
            require(expected.getMessage().contains(message), "Unexpected failure: " + expected);
        }
    }

    private static void check(Path scratch) throws IOException {
        Path editor = scratch.resolve("editor");
        var identity = new EditorSceneIdentity(WORLD, SEED, LAYOUT, true);
        var geometry = new EditorGeometryFile(editor, identity, Set.of("detail-bench"));
        var snapshot = new MaleficEditorProject.Snapshot(List.of(
            new MaleficEditorProject.Placement("edit-1", "detail-bench", 3, 4, 0, 1, 0)), 2);
        String revision = geometry.write(snapshot, null);
        byte[] raw = geometry.reviewBytes(revision);
        require(Arrays.equals(Files.readAllBytes(geometry.path()), raw), "Review changed the saved bytes");
        var rules = new WorldCreationConfig("Review Test", SEED, false, "solo", "normal", "normal",
            1, 0, LAYOUT, WORLD);
        World world = new World(SEED, LAYOUT);
        var manifest = HostCitySceneManifest.prepare(rules, world, SHOP, revision);

        Path file = scratch.resolve("overview.zip");
        CitySceneReviewBundle.write(file, manifest, raw);
        byte[] canonical = Files.readAllBytes(file);
        var decoded = CitySceneReviewBundle.read(file);
        require(decoded.manifest().equals(manifest), "Manifest did not round-trip");
        require(decoded.selection() == null, "An ordinary seeded review gained a facade selection");
        require(Arrays.equals(decoded.geometryDocument(), raw), "Geometry did not round-trip exactly");
        decoded.geometryDocument()[0] = 0;
        require(Arrays.equals(decoded.geometryDocument(), raw), "Bundle shares mutable geometry bytes");
        decoded.manifest().validate(rules, world, revision);

        FileTime sentinel = FileTime.fromMillis(1_700_000_000_000L);
        Files.setLastModifiedTime(file, sentinel);
        CitySceneReviewBundle.write(file, manifest, raw);
        require(Files.getLastModifiedTime(file).equals(sentinel), "Identical export rewrote its target");
        Path second = scratch.resolve("same-content.zip");
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"));
            CitySceneReviewBundle.write(second, manifest, raw);
        } finally {
            TimeZone.setDefault(original);
        }
        require(Arrays.equals(canonical, Files.readAllBytes(second)), "Bundle bytes vary by filename");

        var wrongRevision = new HostCitySceneManifest(WORLD, SEED, LAYOUT, SHOP, "0".repeat(64),
            manifest.recipeRevision());
        reject("saved geometry revision", () -> CitySceneReviewBundle.write(file, wrongRevision, raw));
        require(Arrays.equals(canonical, Files.readAllBytes(file)), "Failed export replaced the bundle");

        var warehouse = HostCitySceneManifest.prepare(rules, world,
            new HostCitySceneManifest.PlotKey(18, 4, "2x2_resource_freight-terminal"), revision);
        reject("different file already occupies", () -> CitySceneReviewBundle.write(file, warehouse, raw));
        require(Arrays.equals(canonical, Files.readAllBytes(file)), "Conflicting valid export replaced the bundle");
        var facade = HostCitySceneSelection.prepare(rules, world, manifest,
            CityFacadeEdit.allowedBays(world, SHOP).get(0));
        Path facadeArchive = scratch.resolve("facade.zip");
        CitySceneReviewBundle.writeFacade(facadeArchive, facade, raw);
        var loaded = CitySceneReviewBundle.read(facadeArchive);
        require(facade.equals(loaded.selection()) && Arrays.equals(raw, loaded.geometryDocument()),
            "Facade review did not preserve exact geometry and typed choice");
        var inconsistent = scratch.resolve("inconsistent-facade.zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(inconsistent))) {
            stored(zip, CitySceneReviewBundle.MANIFEST_NAME, warehouse.encode());
            stored(zip, CitySceneReviewBundle.GEOMETRY_NAME, raw);
            stored(zip, HostCitySceneSelection.FILE_NAME, facade.encode());
        }
        reject("manifest does not match", () -> CitySceneReviewBundle.read(inconsistent));

        var foreign = new HostCitySceneManifest(UUID.randomUUID(), SEED, LAYOUT, SHOP, revision,
            manifest.recipeRevision());
        reject("different world", () -> CitySceneReviewBundle.write(second, foreign, raw));
        String text = new String(raw, StandardCharsets.UTF_8);
        byte[] changed = text.replace("prop.0.x=3.0", "prop.0.x=8.0").getBytes(StandardCharsets.UTF_8);
        reject("revision does not match", () -> CitySceneReviewBundle.write(second, manifest, changed));
        byte[] noncanonical = ("#extra line\n" + text).getBytes(StandardCharsets.UTF_8);
        reject("geometry is not canonical", () -> CitySceneReviewBundle.write(second, manifest, noncanonical));
        Files.write(geometry.path(), noncanonical);
        reject("geometry is not canonical", () -> geometry.reviewBytes(revision));
        require(Arrays.equals(noncanonical, Files.readAllBytes(geometry.path())), "Review rewrote the scene");

        Path bad = scratch.resolve("bad.zip");
        Files.write(bad, Arrays.copyOf(canonical, canonical.length - 8));
        reject("ZIP is not canonical", () -> CitySceneReviewBundle.read(bad));
        Files.write(bad, new byte[EditorGeometryFile.MAX_FILE_BYTES + 4096]);
        reject("oversized", () -> CitySceneReviewBundle.read(bad));

        // Valid payloads under the wrong names or different ZIP method are not the review format.
        try (var zip = new ZipOutputStream(Files.newOutputStream(bad))) {
            zip.putNextEntry(new ZipEntry("other"));
            zip.write(manifest.encode());
        }
        reject("Expected City A review ZIP entry", () -> CitySceneReviewBundle.read(bad));
        try (var zip = new ZipOutputStream(Files.newOutputStream(bad))) {
            zip.putNextEntry(new ZipEntry(CitySceneReviewBundle.MANIFEST_NAME));
            zip.write(manifest.encode());
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry(CitySceneReviewBundle.GEOMETRY_NAME));
            zip.write(raw);
        }
        reject("entry method or size", () -> CitySceneReviewBundle.read(bad));
        try (var files = Files.list(scratch)) {
            require(files.noneMatch(path -> path.getFileName().toString().endsWith(".tmp")),
                "Export leaked a temporary file");
        }
    }

    private static void stored(ZipOutputStream zip, String name, byte[] bytes) throws IOException {
        CRC32 checksum = new CRC32();
        checksum.update(bytes);
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(bytes.length);
        entry.setCrc(checksum.getValue());
        zip.putNextEntry(entry);
        zip.write(bytes);
        zip.closeEntry();
    }

    public static void main(String[] args) throws IOException {
        Path scratch = Files.createTempDirectory("city-scene-review-test-");
        try {
            check(scratch);
            System.out.println("PASS CitySceneReviewBundleTest: exact geometry, manifest linkage, atomic retry and rejection");
        } finally {
            try (var paths = Files.walk(scratch)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
