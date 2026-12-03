package veil;

import java.io.IOException;
import java.util.List;

/** The one reviewed ground opening agrees across the city grid, host movement and rendered surfaces. */
public final class CityOpeningEditTest {
    private static final long SEED = 20261020;
    private static final CityLayout.Version LAYOUT = CityLayout.Version.FRONTAGE;
    private static final HostCitySceneManifest.PlotKey SHOP =
        new HostCitySceneManifest.PlotKey(6, 18, "2x2_safe_barricaded-shop");
    private static final double BAY_X = 40.5, BAY_Z = 120, LINTEL = 2.1;

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }

    private static void refuse(Runnable operation) {
        try {
            operation.run();
            throw new AssertionError("Accepted a mismatched opening edit");
        } catch (IllegalArgumentException expected) {
            // The world and receipt both fail closed.
        }
    }

    private static World.UrbanProp wall(String model, double x, double z, double yaw) {
        return new World.UrbanProp(model, x, z, yaw, 3, 0, 0);
    }

    private static void verifyUnrelatedGeometry(World baseline, World edited) {
        check(baseline.city.plots().equals(edited.city.plots()) && baseline.city.roadTiles().equals(edited.city.roadTiles())
            && baseline.cityTraversal.rooms().equals(edited.cityTraversal.rooms())
            && baseline.cityTraversal.stairs().equals(edited.cityTraversal.stairs()), "Seeded city layout changed");
        var refitted = new CityTraversal(edited.city, UrbanDressing.generate(edited.seed, edited.city, edited.spawns));
        check(refitted.rooms().equals(edited.cityTraversal.rooms()) && refitted.stairs().equals(edited.cityTraversal.stairs()),
            "The adjusted frontage would change an independent stair fit");
        var oldLight = new UrbanLighting(baseline);
        var newLight = new UrbanLighting(edited);
        check(oldLight.lights().equals(newLight.lights()) && oldLight.roomFixtures().equals(newLight.roomFixtures()),
            "A room or street light moved");
        check(baseline.lostSites.sites().equals(edited.lostSites.sites()), "Lost site indexes changed");
        check(baseline.pickups.size() == edited.pickups.size(), "Pickup indexes changed");
        for (int i = 0; i < baseline.pickups.size(); i++) {
            var before = baseline.pickups.get(i);
            var after = edited.pickups.get(i);
            check(before.x == after.x && before.y == after.y && before.kind == after.kind && before.level == after.level,
                "A seeded pickup moved at index " + i);
        }
        var removed = List.of(wall("city-wall-a-5", BAY_X, 119, 0), wall("city-wall-a-door", BAY_X, BAY_Z, Math.PI),
            wall("city-wall-a-1", 41, 118.5, 1.5 * Math.PI));
        var added = List.of(wall("city-wall-a-1", BAY_X, 119, 0),
            wall(CityOpeningEdit.WIDENED_MODEL, BAY_X, BAY_Z, Math.PI), wall("city-wall-a-1", 42, 118.5, 1.5 * Math.PI));
        var oldProps = baseline.urbanProps;
        var newProps = edited.urbanProps;
        check(oldProps.size() == newProps.size() && oldProps.containsAll(removed) && newProps.containsAll(added)
            && oldProps.stream().noneMatch(added::contains) && newProps.stream().noneMatch(removed::contains)
            && oldProps.stream().filter(p -> !removed.contains(p)).toList()
                .equals(newProps.stream().filter(p -> !added.contains(p)).toList()),
            "Changed a prop outside the three affected wall faces or moved the roof");
    }

    private static int verifyThreshold(World baseline, World edited) {
        int differences = 0;
        for (int x = 0; x < World.SIZE; x++) for (int z = 0; z < World.SIZE; z++) {
            boolean changed = x == 41 && z == 119;
            check((baseline.tile(x, z) != edited.tile(x, z)) == changed
                && (baseline.city.tile(x, z) != edited.city.tile(x, z)) == changed,
                "Changed the wrong city tile at " + x + "," + z);
            if (changed) differences++;
        }
        check(edited.worldStructureAt(41.5, 119.5, .1), "Door opening removed parcel protection");
        check(baseline.lineClear(40.5, 120.5, 40.5, 118.5) && edited.lineClear(40.5, 120.5, 40.5, 118.5)
            && !baseline.lineClear(41.5, 120.5, 41.5, 118.5) && edited.lineClear(41.5, 120.5, 41.5, 118.5)
            && !edited.lineClear(39.5, 120.5, 39.5, 118.5), "Ground LOS did not follow the exact new opening");
        var shop = edited.city.plots().stream().filter(plot -> plot.x() == SHOP.x() && plot.y() == SHOP.z())
            .findFirst().orElseThrow();
        check(edited.city.entrances(shop).equals(List.of(new CityLayout.Entrance(CityLayout.Side.SOUTH, 41, 120, 2, true))),
            "Entrance lookup has the wrong center or width");
        return differences;
    }

    private static double cross(double ax, double ay, double bx, double by, double x, double y) {
        return (bx - ax) * (y - ay) - (by - ay) * (x - ax);
    }

    private static boolean covers(GlbMesh wall, double worldX, double height) {
        double x = (BAY_X - worldX) / 3, y = height / 3;
        for (var t : wall.triangles()) {
            double a = cross(t.ax(), t.ay(), t.bx(), t.by(), x, y);
            double b = cross(t.bx(), t.by(), t.cx(), t.cy(), x, y);
            double c = cross(t.cx(), t.cy(), t.ax(), t.ay(), x, y);
            if (a >= -1e-6 && b >= -1e-6 && c >= -1e-6 || a <= 1e-6 && b <= 1e-6 && c <= 1e-6) return true;
        }
        return false;
    }

    private static int verifyInstalledMesh(World edited) throws IOException {
        var scene = new UrbanScene(edited);
        var model = CityOpeningEdit.WIDENED_MODEL;
        check(scene.instances().contains(new UrbanScene.ModelInstance(model, BAY_X, BAY_Z, Math.PI, 3, 1, 0)),
            "The rendered opening did not retain the original 3 m bay transform");
        var wall = scene.models().get(model);
        check(wall != null && wall.triangleCount() == 6
            && wall.surfaces().stream().allMatch(face -> "wall_lines.png".equals(face.texture())),
            "Widened wall has the wrong source mesh or material");
        for (double x : new double[]{40.05, 40.5, 41, 41.5, 41.95})
            check(!covers(wall, x, .5) && !covers(wall, x, LINTEL - .01) && covers(wall, x, LINTEL + .01),
                "Rendered passage/lintel mismatch at X=" + x);
        check(covers(wall, 39.5, .5) && covers(wall, 39.5, LINTEL - .01)
            && covers(CityStructures.mesh("city-wall-a-door"), 41.5, .5), "Wrong jamb was removed");
        return wall.triangleCount();
    }

    private static ArenaSystems.Player stage(ArenaSystems host, double x, double z) {
        var player = host.join(1);
        player.x = x;
        player.y = z;
        player.resetWalkingPose();
        return player;
    }

    private static int walk(ArenaSystems host, ArenaSystems.Player player, double x, double z) {
        double fromX = player.x, fromZ = player.y;
        int steps = (int)Math.ceil(Math.hypot(x - fromX, z - fromZ) / .12);
        for (int i = 1; i <= steps; i++) {
            double tx = fromX + (x - fromX) * i / steps, tz = fromZ + (z - fromZ) * i / steps;
            host.advance(100);
            check(host.move(player.id, tx, tz, 0, 0), "Host blocked expected movement at " + tx + "," + tz);
        }
        return steps;
    }

    private static int verifyHostMovement(World baseline, World originalWidened, CityOpeningEdit edit) {
        var oldHost = new ArenaSystems(baseline, false);
        var oldPlayer = stage(oldHost, 41.5, 120.25);
        oldHost.advance(100);
        check(baseline.canWalk(oldPlayer.x, oldPlayer.y) && !oldHost.move(oldPlayer.id, 41.5, 120.125, 0, 0),
            "The original east jamb did not block movement from a clear approach");
        var widened = new ArenaSystems(originalWidened, false);
        var player = stage(widened, 41.5, 120.5);
        var stairs = originalWidened.cityTraversal.stairs().stream()
            .filter(stair -> stair.plot().x() == SHOP.x() && stair.plot().y() == SHOP.z()).findFirst().orElseThrow();
        double start = -.375, top = stairs.run() + .375;
        double xmin = stairs.worldX(start, 0), zmin = stairs.worldY(start, 0);
        int steps = walk(widened, player, 41.5, 118.5) + walk(widened, player, xmin, 118.5)
            + walk(widened, player, xmin, zmin);
        steps += walk(widened, player, stairs.worldX(top, 0), stairs.worldY(top, 0));
        check(player.walkingPose().level() == 1 && player.walkingPose().stair() == -1
            && player.elevation() == 3, "The widened lane cannot reach the original upper deck");
        steps += walk(widened, player, xmin, zmin) + walk(widened, player, xmin, 118.5)
            + walk(widened, player, 40.5, 118.5) + walk(widened, player, 40.5, 120.5);
        check(player.onGround(), "The original lane cannot return the player to the street");
        var west = new ArenaSystems(new World(SEED, LAYOUT, edit), false);
        var westPlayer = stage(west, 39.5, 120.25);
        west.advance(100);
        check(west.world.canWalk(westPlayer.x, westPlayer.y) && !west.move(westPlayer.id, 39.5, 120.125, 0, 0),
            "The remaining west jamb no longer blocks movement from a clear approach");
        return steps;
    }

    public static void main(String[] args) throws IOException {
        var baseline = new World(SEED, LAYOUT);
        var edit = CityOpeningEdit.approved(baseline, SHOP).orElseThrow();
        var widened = new World(SEED, LAYOUT, edit);
        verifyUnrelatedGeometry(baseline, widened);
        int tiles = verifyThreshold(baseline, widened);
        int triangles = verifyInstalledMesh(widened);
        String recipe = edit.recipeRevision(widened);
        check(recipe.matches("[0-9a-f]{64}") && recipe.equals(edit.recipeRevision(new World(SEED, LAYOUT, edit))),
            "Widened world recipe is not reproducible");
        refuse(() -> edit.recipeRevision(baseline));
        refuse(() -> new World(SEED + 1, LAYOUT, edit));
        refuse(() -> new World(SEED, CityLayout.Version.LEGACY, edit));
        refuse(() -> new CityOpeningEdit(new HostCitySceneManifest.PlotKey(18, 4, "2x2_resource_freight-terminal")));
        check(CityOpeningEdit.approved(widened, SHOP).isEmpty(), "Edited door was eligible to be widened twice");
        int moves = verifyHostMovement(baseline, widened, edit);
        System.out.printf("PASS CITY_OPENING_EDIT tiles=%d props=%d faces=%d rooms=%d stairs=%d lights=%d pickups=%d hostMoves=%d recipe=%s%n",
            tiles, widened.urbanProps.size(), triangles, widened.cityTraversal.rooms().size(),
            widened.cityTraversal.stairs().size(), new UrbanLighting(widened).lights().size(),
            widened.pickups.size(), moves, recipe);
    }
}
