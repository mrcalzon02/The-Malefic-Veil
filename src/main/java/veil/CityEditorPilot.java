package veil;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Meter-scale City A editor assemblies made from existing licensed city parts. */
public final class CityEditorPilot {
    private static final double BAY = CityStructures.BAY;
    private static final double SLAB = CityTraversal.DECK_THICKNESS;
    private static final double STAIR_RUN = 3.80;
    private static final double STAIR_START = .80;
    private static final double LANDING_DEPTH = .45;
    private static final double QUARTER_TURN = Math.PI / 2;
    private static final double MAX_PLOT_SIZE = 10;

    public enum Kind {
        SHOP("a", 2, 2, 1, 0),
        WAREHOUSE("b", 3, 2, 1, 2);

        private final String family;
        private final int columns;
        private final int rows;
        private final int entryColumn;
        private final int stairColumn;

        Kind(String family, int columns, int rows, int entryColumn, int stairColumn) {
            this.family = family;
            this.columns = columns;
            this.rows = rows;
            this.entryColumn = entryColumn;
            this.stairColumn = stairColumn;
        }
    }

    /** Model transforms use glTF vertical Y and horizontal editor X/Z. */
    public record Placement(String model, double x, double z, double yaw, double scale,
                            double elevation) {
        public Placement {
            CityEditorParts.Part known = CityEditorParts.find(model);
            if (known == null || Double.compare(scale, known.nativeScale()) != 0 ||
                !Double.isFinite(x) || !Double.isFinite(z) || !Double.isFinite(elevation) ||
                !Double.isFinite(yaw) || Math.abs(x) > 8192 || Math.abs(z) > 8192 ||
                Math.abs(elevation) > 512 || yaw < 0 || yaw >= 2 * Math.PI)
                throw new IllegalArgumentException("Invalid City A pilot placement: " + model);
        }

        public UrbanScene.ModelInstance instance() {
            return new UrbanScene.ModelInstance(model, x, z, yaw, scale, 1, elevation);
        }
    }

    public record StairRoute(double centerX, double entryZ, double cutStartZ, double topZ,
                             double landingEndZ, double width) {}

    public record Blueprint(Kind kind, double width, double depth, double height, double entryX,
                            double groundFloor, double upperFloor, StairRoute stair,
                            List<Placement> placements) {
        public Blueprint {
            placements = List.copyOf(placements);
        }

        /** Translate the assembly without rescaling its measured source parts. */
        public List<Placement> placementsAt(double x, double z, double elevation) {
            if (!Double.isFinite(x) || !Double.isFinite(z) || !Double.isFinite(elevation) ||
                x < -8192 || x + width > 8192 || z < -8192 || z + depth > 8192 ||
                elevation < -512 || elevation + height > 512)
                throw new IllegalArgumentException("City A pilot exceeds editor document bounds");
            return placements.stream().map(part -> new Placement(
                part.model(), x + part.x(), z + part.z(), part.yaw(), part.scale(),
                elevation + part.elevation())).toList();
        }
    }

    private CityEditorPilot() {}

    /**
     * Builds a 6 × 6 m shop or a 9 × 6 m warehouse with two matching storeys.
     * The local slab starts at Y=0. Street-facing openings face negative Z.
     */
    public static Blueprint build(Kind kind) {
        Objects.requireNonNull(kind, "pilot type");
        double width = kind.columns * BAY;
        double depth = kind.rows * BAY;
        double upperFloor = SLAB + BAY;
        double height = upperFloor + BAY;
        double stairX = cellCenter(kind.stairColumn);
        double entryX = cellCenter(kind.entryColumn);
        var stair = new CityTraversal.Stair(0, null, 0, stairX, STAIR_START,
            CityLayout.Side.SOUTH.ordinal(), STAIR_RUN);
        double openingStart = stair.worldY(CityTraversal.HEADROOM_START, 0);
        double top = stair.worldY(stair.run(), 0);
        var route = new StairRoute(stairX, STAIR_START, openingStart, top,
            top + LANDING_DEPTH, CityTraversal.STAIR_WIDTH);
        checkEnvelope(width, depth, height, entryX, route);

        List<Placement> parts = new ArrayList<>();
        String roof = "city-roof-" + kind.family;
        String floor = roof + "-floor";
        for (int row = 0; row < kind.rows; row++) {
            for (int column = 0; column < kind.columns; column++) {
                double x = cellCenter(column);
                double z = cellCenter(row);
                add(parts, floor, x, z, 0, 0);
                add(parts, CityStructures.deckOpening(floor, stair, x, z), x, z, 0, upperFloor - SLAB);
                add(parts, roof, x, z, 0, height - SLAB);
            }
        }
        surround(parts, kind, width, depth, SLAB, false);
        surround(parts, kind, width, depth, upperFloor, true);
        add(parts, "city-stair-" + kind.family + "-3800", stair.x(), stair.y(),
            stair.heading(), SLAB + stair.lowerElevation());
        return new Blueprint(kind, width, depth, height, entryX, SLAB, upperFloor, route, parts);
    }

    private static void checkEnvelope(double width, double depth, double height, double entryX,
                                      StairRoute stair) {
        double edgeMargin = stair.width() / 2 + CityTraversal.BODY_RADIUS;
        if (Math.max(width, Math.max(depth, height)) > MAX_PLOT_SIZE ||
            stair.centerX() <= edgeMargin || stair.centerX() + edgeMargin >= width ||
            stair.entryZ() - LANDING_DEPTH < CityTraversal.BODY_RADIUS ||
            stair.landingEndZ() + CityTraversal.BODY_RADIUS > depth ||
            Math.abs(entryX - stair.centerX()) <= edgeMargin + .5)
            throw new IllegalStateException("City A pilot does not preserve stair and entry clearance");
    }

    private static void surround(List<Placement> parts, Kind kind, double width, double depth,
                                 double elevation, boolean upper) {
        for (CityLayout.Side side : CityLayout.Side.values()) {
            boolean transverse = side == CityLayout.Side.NORTH || side == CityLayout.Side.SOUTH;
            int count = transverse ? kind.columns : kind.rows;
            for (int bay = 0; bay < count; bay++) {
                double x = transverse ? cellCenter(bay) : side == CityLayout.Side.EAST ? width : 0;
                double z = transverse ? side == CityLayout.Side.SOUTH ? depth : 0 : cellCenter(bay);
                String model = exterior(kind, side, bay, upper);
                add(parts, model, x, z, side.ordinal() * QUARTER_TURN, elevation);
            }
        }
    }

    private static String exterior(Kind kind, CityLayout.Side side, int bay, boolean upper) {
        String wall = "city-wall-" + kind.family;
        if (!upper && side == CityLayout.Side.NORTH && bay == kind.entryColumn)
            return wall + "-door";
        if (side == CityLayout.Side.NORTH || (upper && (bay + side.ordinal()) % 2 == 0))
            return "city-upper-" + kind.family + "-window";
        return wall + "-7";
    }

    private static double cellCenter(int cell) { return (cell + .5) * BAY; }

    private static void add(List<Placement> parts, String model, double x, double z, double yaw,
                            double elevation) {
        CityEditorParts.Part part = CityEditorParts.find(model);
        if (part == null) throw new IllegalStateException("Missing registered pilot part: " + model);
        parts.add(new Placement(model, x, z, yaw, part.nativeScale(), elevation));
    }
}
