package veil;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

/** Trusts the seeded host geometry and rejects impostor plots or scene revisions. */
public final class HostCitySceneManifestTest {
    private static final long SEED = 20261020;
    private static final String REVIEWED = "1".repeat(64);
    private static final String UNREVIEWED = "2".repeat(64);
    private static final UUID WORLD = UUID.fromString("800458f8-bca7-4c8b-b265-0dc21eb819fa");
    private static final HostCitySceneManifest.PlotKey SHOP =
        new HostCitySceneManifest.PlotKey(6, 18, "2x2_safe_barricaded-shop");
    private static final HostCitySceneManifest.PlotKey WAREHOUSE =
        new HostCitySceneManifest.PlotKey(18, 4, "2x2_resource_freight-terminal");

    @FunctionalInterface
    private interface IoOperation { void run() throws IOException; }

    private static WorldCreationConfig rules(UUID id, long seed, CityLayout.Version layout) {
        return new WorldCreationConfig("City A Test", seed, false, "solo", "normal", "normal", 1, 0,
            layout, id);
    }

    private static void require(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }

    private static void refuse(String reason, IoOperation operation) {
        try {
            operation.run();
            throw new AssertionError("Accepted invalid manifest: " + reason);
        } catch (IOException failure) {
            require(failure.getMessage().contains(reason), "Unexpected rejection: " + failure.getMessage());
        }
    }

    private static HostCitySceneManifest decode(byte[] content) throws IOException {
        return HostCitySceneManifest.read(new ByteArrayInputStream(content));
    }

    private static HostCitySceneManifest roundTrip(WorldCreationConfig config, World world,
            HostCitySceneManifest.PlotKey plot) throws IOException {
        var manifest = HostCitySceneManifest.prepare(config, world, plot, REVIEWED);
        var copy = decode(manifest.encode());
        require(copy.equals(manifest) && copy.revision().equals(manifest.revision())
            && Arrays.equals(copy.encode(), manifest.encode()), "Manifest does not round-trip canonically");
        var resolved = copy.validate(config, world, REVIEWED);
        require(resolved.plot().x() == plot.x() && resolved.plot().y() == plot.z()
            && resolved.plot().template().id().equals(plot.template()), "Resolved a different plot");
        require(resolved.entrances().stream().anyMatch(CityLayout.Entrance::roadFacing)
            && resolved.rooms().size() == 2 && resolved.stair().lowerLevel() == 0, "Missing city route");
        require(resolved.parts().stream().anyMatch(part -> part.model().contains("-cut-"))
            && world.urbanProps.containsAll(resolved.parts()), "Manifest does not match shipped placements");
        return copy;
    }

    public static void main(String[] args) throws IOException {
        World generated = new World(SEED, CityLayout.Version.FRONTAGE);
        WorldCreationConfig rules = rules(WORLD, SEED, generated.city.version());
        var shop = roundTrip(rules, generated, SHOP);
        var warehouse = roundTrip(rules, generated, WAREHOUSE);
        require(!shop.recipeRevision().equals(warehouse.recipeRevision()), "Different plots have one recipe");
        World fresh = new World(SEED, generated.city.version());
        require(shop.equals(HostCitySceneManifest.prepare(rules, fresh, SHOP, REVIEWED)),
            "A fresh generation changed the plot recipe digest");
        var differentlyReviewed = HostCitySceneManifest.prepare(rules, fresh, SHOP, UNREVIEWED);
        require(shop.recipeRevision().equals(differentlyReviewed.recipeRevision())
                && !shop.revision().equals(differentlyReviewed.revision()),
            "Review provenance is missing from the manifest revision");

        var otherId = rules(UUID.fromString("a00513c7-052f-4a77-abd2-4aed5fa51a4d"), SEED,
            generated.city.version());
        refuse("different saved world", () -> shop.validate(otherId, generated, REVIEWED));
        var legacy = new World(SEED, CityLayout.Version.LEGACY);
        var legacyRules = rules(WORLD, SEED, legacy.city.version());
        var legacyShop = roundTrip(legacyRules, legacy,
            new HostCitySceneManifest.PlotKey(16, 12, "2x2_safe_barricaded-shop"));
        require(!shop.recipeRevision().equals(legacyShop.recipeRevision()), "Layout is missing from recipe revision");
        refuse("different saved world", () -> shop.validate(legacyRules, legacy, REVIEWED));
        refuse("seed or layout", () -> shop.validate(rules, legacy, REVIEWED));
        refuse("seed or layout", () -> shop.validate(rules(WORLD, SEED + 1, generated.city.version()),
            generated, REVIEWED));
        refuse("reviewed editor revision", () -> differentlyReviewed.validate(rules, generated, REVIEWED));

        var falseRecipe = new HostCitySceneManifest(shop.worldId(), shop.seed(), shop.layout(),
            SHOP, REVIEWED, warehouse.recipeRevision());
        refuse("recipe revision changed", () -> decode(falseRecipe.encode()).validate(rules, generated, REVIEWED));
        var wrongAnchor = new HostCitySceneManifest.PlotKey(SHOP.x(), SHOP.z() + 1, SHOP.template());
        refuse("Exact City A plot", () -> HostCitySceneManifest.prepare(rules, generated, wrongAnchor, REVIEWED));
        var wrongTemplate = new HostCitySceneManifest.PlotKey(SHOP.x(), SHOP.z(), WAREHOUSE.template());
        refuse("Exact City A plot", () -> HostCitySceneManifest.prepare(rules, generated, wrongTemplate, REVIEWED));
        var open = generated.city.plots().stream().filter(
            p -> p.template().category() == CityLayout.Category.OPEN).findFirst().orElseThrow();
        var openKey = new HostCitySceneManifest.PlotKey(open.x(), open.y(), open.template().id());
        refuse("outside the City A host pilot", () -> HostCitySceneManifest.prepare(rules, generated, openKey, REVIEWED));

        World blockedDoor = new World(SEED + 1, CityLayout.Version.LEGACY);
        var blockedDoorRules = rules(WORLD, blockedDoor.seed, blockedDoor.city.version());
        var blockedDoorPlot = new HostCitySceneManifest.PlotKey(17, 5, "2x2_resource_freight-terminal");
        refuse("open road-facing entrance", () ->
            HostCitySceneManifest.prepare(blockedDoorRules, blockedDoor, blockedDoorPlot, REVIEWED));

        String text = new String(shop.encode(), StandardCharsets.US_ASCII);
        refuse("Invalid City A scene manifest", () -> decode(
            text.replace("plot-x=6", "plot-x=06").getBytes(StandardCharsets.US_ASCII)));
        refuse("Invalid City A scene manifest", () -> decode(
            text.replace("layout=2", "layout=4").getBytes(StandardCharsets.US_ASCII)));
        refuse("Invalid City A scene manifest", () -> decode(
            text.replace("plot-x=6", "plot-x=99").getBytes(StandardCharsets.US_ASCII)));
        refuse("Unknown or malformed", () -> decode((text + "editor=duplicate\n").getBytes(StandardCharsets.US_ASCII)));
        refuse("size limit", () -> decode(new byte[513]));
        require(shop.equals(HostCitySceneManifest.prepare(rules, generated, SHOP, REVIEWED)),
            "Failed validation changed live seeded geometry");
        System.out.println("PASS HostCitySceneManifestTest: shop, warehouse, legacy layout, canonical round trip, provenance, tampering");
    }
}
