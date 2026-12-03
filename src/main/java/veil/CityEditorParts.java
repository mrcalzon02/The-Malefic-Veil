package veil;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** The measured City A parts already used by the shipped seeded-city renderer. */
public final class CityEditorParts {
    public enum Role { FLOOR, WALL, ROOF, WINDOW, DOORWAY, STAIR }

    public record Part(String id, String building, Role role, double nativeScale) {
        public String label() {
            return building + " " + switch (role) {
                case FLOOR -> id.contains("-cut-") ? "floor (stair opening)" : "floor";
                case WALL -> "wall";
                case ROOF -> "roof";
                case WINDOW -> "window wall (open frame)";
                case DOORWAY -> "doorway wall (open passage)";
                case STAIR -> "stair (3 m rise)";
            };
        }
    }

    private enum Mount { DECK, EDGE, FLIGHT }

    public record Pose(double x, double z, double yaw, double scale, double elevation) {}
    public record Socket(String mount, long xMm, long zMm, long elevationMm) {}

    private static final double QUARTER_TURN = Math.PI / 2;
    private static final double HALF_BAY = CityStructures.BAY / 2.0;
    private static final double FLIGHT_START_OFFSET = .70;
    private static final double TOLERANCE = .0001;

    private static final Map<String, Part> PARTS = List.of(
        new Part("city-roof-a-floor", "Shop", Role.FLOOR, CityStructures.BAY),
        new Part("city-wall-a-7", "Shop", Role.WALL, CityStructures.BAY),
        new Part("city-roof-a", "Shop", Role.ROOF, CityStructures.BAY),
        new Part("city-upper-a-window", "Shop", Role.WINDOW, CityStructures.BAY),
        new Part("city-wall-a-door", "Shop", Role.DOORWAY, CityStructures.BAY),
        new Part("city-stair-a-3800", "Shop", Role.STAIR, 1),
        new Part("city-roof-b-floor", "Warehouse", Role.FLOOR, CityStructures.BAY),
        new Part("city-wall-b-7", "Warehouse", Role.WALL, CityStructures.BAY),
        new Part("city-roof-b", "Warehouse", Role.ROOF, CityStructures.BAY),
        new Part("city-upper-b-window", "Warehouse", Role.WINDOW, CityStructures.BAY),
        new Part("city-wall-b-door", "Warehouse", Role.DOORWAY, CityStructures.BAY),
        new Part("city-stair-b-3800", "Warehouse", Role.STAIR, 1),
        new Part("city-roof-a-floor-cut-920_1620_2080_3000", "Shop lower opening", Role.FLOOR, CityStructures.BAY),
        new Part("city-roof-a-floor-cut-920_0_2080_1600", "Shop upper opening", Role.FLOOR, CityStructures.BAY),
        new Part("city-roof-b-floor-cut-920_1620_2080_3000", "Warehouse lower opening", Role.FLOOR, CityStructures.BAY),
        new Part("city-roof-b-floor-cut-920_0_2080_1600", "Warehouse upper opening", Role.FLOOR, CityStructures.BAY)
    ).stream().collect(Collectors.toUnmodifiableMap(Part::id, part -> part));

    private CityEditorParts() {}

    public static Part find(String id) {
        return id == null ? null : PARTS.get(id);
    }

    public static Set<String> ids() {
        return PARTS.keySet();
    }

    private static Mount mount(Part part) {
        return switch (part.role()) {
            case FLOOR, ROOF -> Mount.DECK;
            case WALL, WINDOW, DOORWAY -> Mount.EDGE;
            case STAIR -> Mount.FLIGHT;
        };
    }

    private static double bay(double coordinate, double offset) {
        return Math.rint((coordinate - offset) / CityStructures.BAY) * CityStructures.BAY + offset;
    }

    /** Each mounting family uses a distinct anchor on the 3 m bay grid. */
    public static Pose snap(Part part, double x, double z, double yaw, double elevation) {
        long turns = Math.round(yaw / QUARTER_TURN);
        double snappedYaw = turns * QUARTER_TURN;
        return switch (mount(part)) {
            case DECK -> new Pose(bay(x, HALF_BAY), bay(z, HALF_BAY), snappedYaw,
                part.nativeScale(), bay(elevation, 0));
            case EDGE -> {
                boolean parallelToX = turns % 2 == 0;
                yield new Pose(bay(x, parallelToX ? HALF_BAY : 0),
                    bay(z, parallelToX ? 0 : HALF_BAY), snappedYaw, part.nativeScale(),
                    bay(elevation, CityTraversal.DECK_THICKNESS));
            }
            case FLIGHT -> {
                double dx = Math.sin(snappedYaw) * FLIGHT_START_OFFSET;
                double dz = -Math.cos(snappedYaw) * FLIGHT_START_OFFSET;
                yield new Pose(bay(x - dx, HALF_BAY) + dx, bay(z - dz, HALF_BAY) + dz,
                    snappedYaw, part.nativeScale(), bay(elevation, CityTraversal.DECK_THICKNESS));
            }
        };
    }

    /** Validate the actual saved transform before deriving its occupancy key. */
    public static Socket socket(Part part, double x, double z, double yaw, double scale, double elevation) {
        Pose snapped = snap(part, x, z, yaw, elevation);
        if (Math.abs(snapped.x() - x) > TOLERANCE
                || Math.abs(snapped.z() - z) > TOLERANCE
                || Math.abs(snapped.yaw() - yaw) > TOLERANCE
                || Math.abs(snapped.scale() - scale) > TOLERANCE
                || Math.abs(snapped.elevation() - elevation) > TOLERANCE) {
            throw new IllegalArgumentException(part.label() + " requires its 3 m bay anchor and native scale");
        }
        Mount mount = mount(part);
        if (mount == Mount.FLIGHT) {
            // Both headings use the same bay centre even though the first
            // tread sits at a different offset from it.
            x -= Math.sin(snapped.yaw()) * FLIGHT_START_OFFSET;
            z += Math.cos(snapped.yaw()) * FLIGHT_START_OFFSET;
        }
        return new Socket(mount.name(), Math.round(x * 1000), Math.round(z * 1000),
            Math.round(elevation * 1000));
    }

    public static GlbMesh mesh(String id) throws IOException {
        if (find(id) == null) throw new IOException("Unregistered City A editor part " + id);
        return CityStructures.mesh(id);
    }
}
