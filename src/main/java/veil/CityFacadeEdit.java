package veil;

import java.io.IOException;
import java.util.List;

/** One shape-preserving solid upper facade panel replacement on an exact City A shop. */
public record CityFacadeEdit(HostCitySceneManifest.PlotKey plot, int level, CityLayout.Side side,
                             int bay, String expectedModel, String replacementModel) implements CitySceneEdit {
    public static final String EXPECTED_MODEL = "city-wall-a-7";
    public static final String REPLACEMENT_MODEL = "city-wall-b-7";

    public CityFacadeEdit {
        if (plot == null || level != 1 || side == null || bay < 0 || bay >= World.SIZE / CityStructures.BAY
                || !EXPECTED_MODEL.equals(expectedModel) || !REPLACEMENT_MODEL.equals(replacementModel))
            throw new IllegalArgumentException("Invalid City A upper facade edit");
    }

    /** Returns the generated solid bays on this reviewed shop that can accept the approved panel. */
    public static List<CityFacadeEdit> allowedBays(World world, HostCitySceneManifest.PlotKey plot) {
        return generatedBays(world, plot).stream()
            .filter(bay -> slotIndex(world.urbanProps, bay.prop()) >= 0)
            .map(bay -> new CityFacadeEdit(plot, bay.level(), bay.side(), bay.index(),
                EXPECTED_MODEL, REPLACEMENT_MODEL))
            .toList();
    }

    private static List<CityStructures.UpperBay> generatedBays(World world,
            HostCitySceneManifest.PlotKey key) {
        if (key == null || world.city.version() != CityLayout.Version.FRONTAGE
                || !key.template().endsWith("_barricaded-shop")
                || !HostCitySceneManifest.reviewablePlots(world).contains(key) || !Geometry.APPROVED)
            return List.of();
        var plot = world.city.plots().stream()
            .filter(p -> p.x() == key.x() && p.y() == key.z() && p.template().id().equals(key.template()))
            .findFirst().orElseThrow();
        return CityStructures.upperFacadeBays(world.city, plot, world.cityTraversal).stream()
            .filter(bay -> bay.level() == 1 && validStockPanel(bay.prop()))
            .toList();
    }

    private static boolean validStockPanel(World.UrbanProp prop) {
        return EXPECTED_MODEL.equals(prop.model()) && prop.radius() == 0 && prop.scale() == CityStructures.BAY;
    }

    void applyTo(World world) {
        var stock = generatedBays(world, plot).stream()
            .filter(candidate -> candidate.level() == level && candidate.side() == side && candidate.index() == bay)
            .findFirst().orElseThrow(() -> new IllegalArgumentException("City A facade bay is not approved"));
        World.UrbanProp prop = stock.prop();
        int index = slotIndex(world.urbanProps, prop);
        if (index < 0) throw new IllegalArgumentException("City A facade bay requires exactly one original panel");
        world.urbanProps.set(index, new World.UrbanProp(replacementModel, prop.x(), prop.y(),
            prop.heading(), prop.scale(), prop.radius(), prop.heightOffset()));
    }

    /** Match the exact generated seat and reject any missing, duplicate or modified occupant. */
    private static int slotIndex(List<World.UrbanProp> props, World.UrbanProp expected) {
        int index = -1;
        for (int i = 0; i < props.size(); i++) {
            var prop = props.get(i);
            if (prop.x() != expected.x() || prop.y() != expected.y()
                    || prop.heightOffset() != expected.heightOffset())
                continue;
            if (index >= 0 || !expected.equals(prop)) return -1;
            index = i;
        }
        return index;
    }

    /** The runtime mesh cache is immutable. Check the approved pair once when needed. */
    private static final class Geometry {
        static final boolean APPROVED = approvePair();

        private static boolean approvePair() {
            try {
                var stock = CityStructures.mesh(EXPECTED_MODEL);
                var replacement = CityStructures.mesh(REPLACEMENT_MODEL);
                return validQuad(stock, "wall_lines.png") && validQuad(replacement, "metal_wall.png");
            } catch (IOException | IllegalArgumentException invalid) {
                return false;
            }
        }

        private static boolean validQuad(GlbMesh mesh, String texture) {
            // Verify both triangles cover the full native quad with the same exterior-facing winding.
            float[] lower = {-.5f, 1, 0, .5f, 0, 0, -.5f, 0, 0};
            float[] upper = {.5f, 0, 0, -.5f, 1, 0, .5f, 1, 0};
            return mesh.triangleCount() == 2
                && sameCoordinates(vertices(mesh.triangles().get(0)), lower)
                && sameCoordinates(vertices(mesh.triangles().get(1)), upper)
                && mesh.surfaces().stream().allMatch(surface -> surface.alphaMode() == GlbMesh.AlphaMode.OPAQUE
                    && texture.equals(surface.texture()));
        }

        private static float[] vertices(GlbMesh.Triangle triangle) {
            return new float[]{ triangle.ax(), triangle.ay(), triangle.az(),
                triangle.bx(), triangle.by(), triangle.bz(), triangle.cx(), triangle.cy(), triangle.cz() };
        }

        private static boolean sameCoordinates(float[] first, float[] second) {
            for (int i = 0; i < first.length; i++)
                if (!(Math.abs(first[i] - second[i]) <= 1e-6f)) return false;
            return true;
        }
    }
}
