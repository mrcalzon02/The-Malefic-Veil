package veil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Widens the reference shop's south entrance one metre east, within its original three-metre bay. */
public record CityOpeningEdit(HostCitySceneManifest.PlotKey plot) implements CitySceneEdit {
    public static final String WIDENED_MODEL = "city-wall-a-door-wide-east";
    private static final String STOCK_MODEL = "city-wall-a-door";
    private static final long REFERENCE_SEED = 20261020L;
    private static final HostCitySceneManifest.PlotKey REFERENCE_PLOT =
        new HostCitySceneManifest.PlotKey(6, 18, "2x2_safe_barricaded-shop");
    static final int OPENED_X = 41, OPENED_Z = 119;
    static final CityLayout.Entrance STOCK_ENTRANCE =
        new CityLayout.Entrance(CityLayout.Side.SOUTH, 40.5, 120, 1, true);
    static final CityLayout.Entrance WIDENED_ENTRANCE =
        new CityLayout.Entrance(CityLayout.Side.SOUTH, 41, 120, 2, true);

    public CityOpeningEdit {
        if (!REFERENCE_PLOT.equals(plot)) throw new IllegalArgumentException("Unknown shop opening edit");
    }

    /** Offer only the exact original shop door with its original east and west jambs. */
    public static Optional<CityOpeningEdit> approved(World baseline, HostCitySceneManifest.PlotKey plot) {
        if (!REFERENCE_PLOT.equals(plot)) return Optional.empty();
        var shop = referenceShop(baseline);
        if (shop.isEmpty() || !baseline.city.entrances(shop.get()).equals(List.of(STOCK_ENTRANCE))
                || !threshold(baseline, false) || !uniqueBay(baseline.urbanProps, STOCK_MODEL)
                || !HostCitySceneManifest.reviewablePlots(baseline).contains(plot))
            return Optional.empty();
        return Optional.of(new CityOpeningEdit(plot));
    }

    void applyTo(World world, byte[][] collision) {
        if (approved(world, plot).isEmpty())
            throw new IllegalArgumentException("City opening does not match the exact generated shop door");
        var shop = referenceShop(world).orElseThrow();
        var original = shell(world, shop);
        int start = exactShellIndex(world.urbanProps, original);
        world.city.widenReferenceShopOpening(shop);
        collision[OPENED_X][OPENED_Z] = 0;
        var widened = shell(world, shop);
        if (!uniqueBay(widened, WIDENED_MODEL) || widened.stream().anyMatch(World.UrbanProp::solid))
            throw new IllegalArgumentException("Widened shop door did not assemble in the original bay");
        world.urbanProps.subList(start, start + original.size()).clear();
        world.urbanProps.addAll(start, widened);
        checkWidened(world, shop);
    }

    /** Binds the installed shell, threshold, nearby obstacles, rooms, stair and the rendered cut. */
    public String recipeRevision(World edited) {
        var shop = referenceShop(edited).orElseThrow(() -> new IllegalArgumentException("Wrong shop world"));
        checkWidened(edited, shop);
        try {
            var rules = new WorldCreationConfig("Reference Shop", edited.seed, false, "solo",
                "normal", "normal", 1, 0, edited.city.version(), new UUID(0, 0));
            var hostRecipe = HostCitySceneManifest.prepare(rules, edited, plot, "0".repeat(64)).recipeRevision();
            var mesh = CityStructures.mesh(WIDENED_MODEL);
            var digest = MessageDigest.getInstance("SHA-256");
            var recipe = new StringBuilder("city-a-widened-shop-recipe-v1\n").append(hostRecipe).append('\n');
            for (var face : mesh.surfaces()) {
                var t = face.triangle();
                recipe.append(face.texture()).append('|').append(face.alphaMode()).append('|').append(t.rgb())
                    .append('|').append(face.tintRgb());
                for (float value : new float[]{t.ax(), t.ay(), t.az(), t.bx(), t.by(), t.bz(), t.cx(), t.cy(), t.cz(),
                        face.au(), face.av(), face.bu(), face.bv(), face.cu(), face.cv(),
                        face.opacity(), face.alphaCutoff()})
                    recipe.append('|').append(Float.toHexString(value));
                recipe.append('\n');
            }
            return HexFormat.of().formatHex(digest.digest(recipe.toString().getBytes(StandardCharsets.US_ASCII)));
        } catch (IOException invalid) {
            throw new IllegalArgumentException("Cannot verify the widened shop recipe", invalid);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Optional<CityLayout.Plot> referenceShop(World world) {
        if (world == null || world.seed != REFERENCE_SEED || world.city.version() != CityLayout.Version.FRONTAGE)
            return Optional.empty();
        return world.city.plots().stream().filter(p -> p.x() == REFERENCE_PLOT.x() && p.y() == REFERENCE_PLOT.z()
            && p.template().id().equals(REFERENCE_PLOT.template())).findFirst();
    }

    private static boolean threshold(World world, boolean widened) {
        for (int x = OPENED_X - 2; x <= OPENED_X; x++) {
            boolean clear = x == OPENED_X - 1 || (x == OPENED_X && widened);
            if ((world.city.tile(x, OPENED_Z) == 0) != clear || (world.tile(x, OPENED_Z) == 0) != clear)
                return false;
        }
        return world.worldStructureAt(OPENED_X + .5, OPENED_Z + .5, .1);
    }

    private static boolean uniqueBay(List<World.UrbanProp> parts, String model) {
        var bay = parts.stream().filter(part -> part.x() == STOCK_ENTRANCE.x() && part.y() == STOCK_ENTRANCE.y()
            && part.heading() == Math.PI && part.heightOffset() == 0).toList();
        return bay.size() == 1 && bay.get(0).equals(new World.UrbanProp(model, STOCK_ENTRANCE.x(),
            STOCK_ENTRANCE.y(), Math.PI, CityLayout.SECTION, 0));
    }

    private static List<World.UrbanProp> shell(World world, CityLayout.Plot shop) {
        var parts = new ArrayList<World.UrbanProp>();
        CityStructures.place(world.city, shop, world.cityTraversal, parts);
        return parts;
    }

    private static int exactShellIndex(List<World.UrbanProp> installed, List<World.UrbanProp> expected) {
        int at = Collections.indexOfSubList(installed, expected);
        if (at < 0 || at != Collections.lastIndexOfSubList(installed, expected))
            throw new IllegalArgumentException("Exact shop shell is missing or repeated");
        return at;
    }

    private static void checkWidened(World world, CityLayout.Plot shop) {
        if (!world.city.entrances(shop).equals(List.of(WIDENED_ENTRANCE))
            || !threshold(world, true) || !uniqueBay(world.urbanProps, WIDENED_MODEL))
            throw new IllegalArgumentException("World does not have the verified widened shop entrance");
        exactShellIndex(world.urbanProps, shell(world, shop));
        for (int x = OPENED_X - 1; x <= OPENED_X; x++) {
            double lane = x + .5;
            if (!world.lineClear(lane, 120.5, lane, 118.5))
                throw new IllegalArgumentException("Widened shop lane is obstructed");
            for (double z = 118.5; z <= 120.5; z += .125)
                if (!world.canWalk(lane, z))
                    throw new IllegalArgumentException("Widened shop lane has no walking clearance");
        }
    }
}
