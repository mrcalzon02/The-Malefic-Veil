package veil;

import java.io.IOException;
import java.util.List;

/** Checks the reviewed panel swap against the ordinary city runtime and its collision authority. */
public final class CityFacadeEditTest {
    private static final long SEED = 20261020;
    private static final CityLayout.Version LAYOUT = CityLayout.Version.FRONTAGE;
    private static final HostCitySceneManifest.PlotKey SHOP =
        new HostCitySceneManifest.PlotKey(6, 18, "2x2_safe_barricaded-shop");
    private static final String STOCK = CityFacadeEdit.EXPECTED_MODEL;
    private static final String REPLACEMENT = CityFacadeEdit.REPLACEMENT_MODEL;
    private static final CityFacadeEdit EDIT = edit(SHOP, CityLayout.Side.NORTH, 1);
    private static final World.UrbanProp ORIGINAL = new World.UrbanProp(STOCK, 40.5, 114.015, 0, 3, 0, 3);
    private static final World.UrbanProp APPROVED = new World.UrbanProp(REPLACEMENT, 40.5, 114.015, 0, 3, 0, 3);

    private static CityFacadeEdit edit(HostCitySceneManifest.PlotKey plot, CityLayout.Side side, int bay) {
        return new CityFacadeEdit(plot, 1, side, bay, STOCK, REPLACEMENT);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void refuse(Runnable invalid) {
        try {
            invalid.run();
            throw new AssertionError("Accepted an invalid facade edit");
        } catch (IllegalArgumentException expected) {
            // A rejected edit must never reach the runtime scene.
        }
    }

    private static int checkProps(World baseline, World edited) {
        check(baseline.urbanProps.size() == edited.urbanProps.size(), "Facade changed the prop count");
        int differences = 0;
        for (int i = 0; i < baseline.urbanProps.size(); i++) {
            var before = baseline.urbanProps.get(i);
            var after = edited.urbanProps.get(i);
            if (before.equals(after)) continue;
            check(ORIGINAL.equals(before) && APPROVED.equals(after), "Facade changed an unexpected prop or pose");
            differences++;
        }
        check(differences == 1, "Facade should replace exactly one prop");
        check(baseline.urbanProps.stream().filter(World.UrbanProp::solid).toList()
                .equals(edited.urbanProps.stream().filter(World.UrbanProp::solid).toList()),
            "Facade changed solid obstacle placements");
        return differences;
    }

    private static void checkScenes(World baseline, World edited) throws IOException {
        var before = new UrbanScene(baseline);
        var after = new UrbanScene(edited);
        check(before.instances().size() == after.instances().size(), "Scene instance count changed");
        var original = new UrbanScene.ModelInstance(STOCK, 40.5, 114.015, 0, 3, 1, 3);
        var approved = new UrbanScene.ModelInstance(REPLACEMENT, 40.5, 114.015, 0, 3, 1, 3);
        int index = before.instances().indexOf(original);
        check(index >= 0 && after.instances().get(index).equals(approved), "Scene does not draw the accepted panel");
        for (int i = 0; i < before.instances().size(); i++)
            if (i != index) check(before.instances().get(i).equals(after.instances().get(i)),
                "Scene changed unrelated geometry or lighting");
    }

    private static void checkCollision(World baseline, World edited) {
        check(baseline.city.plots().equals(edited.city.plots())
            && baseline.city.roadTiles().equals(edited.city.roadTiles())
            && baseline.cityTraversal.rooms().equals(edited.cityTraversal.rooms())
            && baseline.cityTraversal.stairs().equals(edited.cityTraversal.stairs()),
            "Facade changed city layout, rooms, or stairs");
        for (int x = 0; x < World.SIZE; x++) for (int z = 0; z < World.SIZE; z++) {
            double cx = x + .5, cz = z + .5;
            check(baseline.tile(x, z) == edited.tile(x, z)
                && baseline.canWalk(cx, cz) == edited.canWalk(cx, cz)
                && baseline.worldStructureAt(cx, cz, .19) == edited.worldStructureAt(cx, cz, .19),
                "Facade changed ground collision at " + x + "," + z);
        }
        check(baseline.lineClear(40.5, 119.6, 40.5, 120.4)
                && edited.lineClear(40.5, 119.6, 40.5, 120.4)
                && !baseline.cityTraversal.clearOnLevel(1, 40.5, 114.4, 40.5, 113.6)
                && !edited.cityTraversal.clearOnLevel(1, 40.5, 114.4, 40.5, 113.6),
            "The street opening or closed upper perimeter changed");
    }

    private static void checkShopStair(World baseline, World edited) {
        var flight = baseline.cityTraversal.stairs().stream().filter(s -> s.plot().x() == SHOP.x()
            && s.plot().y() == SHOP.z()).findFirst().orElseThrow();
        double base = -.375, landing = flight.run() + .375;
        var baselinePose = new CityTraversal.Pose(flight.worldX(base, 0), flight.worldY(base, 0), 0, 0, -1);
        var editedPose = baselinePose;
        for (int leg = 0; leg < 2; leg++) {
            for (int step = 1; step <= 64; step++) {
                double t = (leg == 0 ? step : 64 - step) / 64.0;
                double along = base + (landing - base) * t;
                double x = flight.worldX(along, 0), z = flight.worldY(along, 0);
                baselinePose = baseline.cityTraversal.step(baselinePose, x, z);
                editedPose = edited.cityTraversal.step(editedPose, x, z);
                check(baselinePose != null && baselinePose.equals(editedPose), "Shop stair traversal diverged");
            }
            check(editedPose.level() == 1 - leg && editedPose.stair() == -1, "Shop landing lost support");
        }
    }

    private static void checkRejections(World baseline) {
        var otherSite = new HostCitySceneManifest.PlotKey(7, 18, SHOP.template());
        var warehouse = new HostCitySceneManifest.PlotKey(18, 4, "2x2_resource_freight-terminal");
        refuse(() -> new World(SEED, LAYOUT, edit(otherSite, CityLayout.Side.NORTH, 1)));
        refuse(() -> new World(SEED, LAYOUT, edit(warehouse, CityLayout.Side.NORTH, 1)));
        refuse(() -> new World(SEED, LAYOUT, edit(SHOP, CityLayout.Side.NORTH, 0)));
        refuse(() -> new World(SEED, LAYOUT, edit(SHOP, CityLayout.Side.NORTH, 9)));
        refuse(() -> new World(SEED, CityLayout.Version.LEGACY, EDIT));
        refuse(() -> new CityFacadeEdit(SHOP, 0, CityLayout.Side.NORTH, 1, STOCK, REPLACEMENT));
        refuse(() -> edit(SHOP, null, 1));
        refuse(() -> edit(SHOP, CityLayout.Side.NORTH, -1));
        refuse(() -> new CityFacadeEdit(SHOP, 1, CityLayout.Side.NORTH, 1, REPLACEMENT, STOCK));
        refuse(() -> new CityFacadeEdit(SHOP, 1, CityLayout.Side.NORTH, 1, STOCK, "city-upper-b-window"));
        int index = baseline.urbanProps.indexOf(ORIGINAL);
        baseline.urbanProps.add(ORIGINAL);
        assertUntouchedAfterRejection(baseline);
        baseline.urbanProps.set(baseline.urbanProps.size() - 1, APPROVED);
        assertUntouchedAfterRejection(baseline);
        baseline.urbanProps.remove(baseline.urbanProps.size() - 1);
        baseline.urbanProps.remove(index);
        assertUntouchedAfterRejection(baseline);
        baseline.urbanProps.add(index, new World.UrbanProp(STOCK, 40.5, 114.015, 0, 3, .1, 3));
        assertUntouchedAfterRejection(baseline);
    }

    private static void assertUntouchedAfterRejection(World baseline) {
        var props = List.copyOf(baseline.urbanProps);
        refuse(() -> EDIT.applyTo(baseline));
        check(props.equals(baseline.urbanProps), "Invalid edit partly changed scene props");
        check(!CityFacadeEdit.allowedBays(baseline, SHOP).contains(EDIT), "Editor offered a malformed slot");
    }

    public static void main(String[] args) throws IOException {
        var baseline = new World(SEED, LAYOUT);
        var bays = CityFacadeEdit.allowedBays(baseline, SHOP);
        check(bays.equals(List.of(EDIT, edit(SHOP, CityLayout.Side.NORTH, 3),
            edit(SHOP, CityLayout.Side.EAST, 0), edit(SHOP, CityLayout.Side.WEST, 0))),
            "The approved list must follow exact generated upper solid bays");
        var edited = new World(SEED, LAYOUT, EDIT);
        int shifts = checkProps(baseline, edited);
        checkScenes(baseline, edited);
        checkCollision(baseline, edited);
        checkShopStair(baseline, edited);
        checkRejections(baseline);
        System.out.printf("PASS CITY_FACADE_EDIT allowedBays=%d propReplacements=%d collisionTiles=%d stairSteps=128 rejected=14%n",
            bays.size(), shifts, World.SIZE * World.SIZE);
    }
}
