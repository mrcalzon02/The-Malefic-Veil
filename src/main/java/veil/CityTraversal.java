package veil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Seeded room floors and stair connections shared by collision and scene assembly. */
public final class CityTraversal {
    static final int BAY = CityLayout.SECTION;
    static final double DECK_THICKNESS = .21;
    static final double BODY_RADIUS = .19;
    static final double STAIR_WIDTH = 1.16;
    static final double HEADROOM_START = .82;
    private static final double LANDING = .45;
    private static final int[] DX = {0, 1, 0, -1};
    private static final int[] DY = {-1, 0, 1, 0};

    public record Pose(double x, double y, double elevation, int level, int stair) {}

    public record Room(CityLayout.Plot plot, int level, double minX, double minY, double maxX, double maxY) {
        public double elevation() { return level * BAY; }
        public double ceiling() { return elevation() + BAY - DECK_THICKNESS; }

        public boolean contains(double x, double y, double margin) {
            return x >= minX + margin && x < maxX - margin && y >= minY + margin && y < maxY - margin;
        }

        int depth(int side) {
            return (int)Math.round((side % 2 == 0 ? maxY - minY : maxX - minX) / BAY);
        }

        Room wing(int side, int depth, int nextLevel) {
            double size = depth * BAY;
            return switch (side) {
                case 0 -> new Room(plot, nextLevel, minX, minY, maxX, minY + size);
                case 1 -> new Room(plot, nextLevel, maxX - size, minY, maxX, maxY);
                case 2 -> new Room(plot, nextLevel, minX, maxY - size, maxX, maxY);
                default -> new Room(plot, nextLevel, minX, minY, minX + size, maxY);
            };
        }
    }

    public record Stair(int id, CityLayout.Plot plot, int lowerLevel, double x, double y, int side, double run) {
        public double along(double worldX, double worldY) {
            return (worldX - x) * DX[side] + (worldY - y) * DY[side];
        }
        public double across(double worldX, double worldY) {
            return (worldX - x) * DY[side] - (worldY - y) * DX[side];
        }
        public double worldX(double along, double across) {
            return x + along * DX[side] + across * DY[side];
        }
        public double worldY(double along, double across) {
            return y + along * DY[side] - across * DX[side];
        }
        public double heading() { return (side + 2) % 4 * Math.PI / 2; }
        public double lowerElevation() { return lowerLevel * BAY; }

        public double elevationAt(double along) {
            return lowerElevation() + BAY * Math.max(0, Math.min(1, along / run));
        }

        public boolean openingContains(double worldX, double worldY, double margin) {
            double along = along(worldX, worldY);
            return along > HEADROOM_START - margin && along < run + margin &&
                Math.abs(across(worldX, worldY)) < STAIR_WIDTH / 2 + margin;
        }

        private boolean upperLandingContains(double worldX, double worldY, double margin) {
            double along = along(worldX, worldY);
            return along > run - margin && along < run + LANDING + margin &&
                Math.abs(across(worldX, worldY)) < STAIR_WIDTH / 2 + margin;
        }

        public boolean clearanceContains(double worldX, double worldY, double margin) {
            double along = along(worldX, worldY);
            return along > -LANDING - margin && along < run + LANDING + margin &&
                Math.abs(across(worldX, worldY)) < STAIR_WIDTH / 2 + margin;
        }
    }

    private record Building(List<Room> rooms, List<Stair> stairs) {}

    private final Map<CityLayout.Plot, Building> buildings = new HashMap<>();
    private final Room[][][] footprint = new Room[3][CityLayout.GRID][CityLayout.GRID];
    private final List<Room> rooms;
    private final List<Stair> stairs;

    public CityTraversal(CityLayout city) { this(city, List.of()); }

    CityTraversal(CityLayout city, List<World.UrbanProp> dressing) {
        List<Room> installedRooms = new ArrayList<>();
        List<Stair> installedStairs = new ArrayList<>();
        for (CityLayout.Plot plot : city.plots()) {
            int storeys = CityStructures.storeys(plot);
            if (storeys == 0) continue;
            int front = frontage(city, plot);
            Room ground = new Room(plot, 0, plot.x() * CityLayout.CELL, plot.y() * CityLayout.CELL,
                plot.right() * CityLayout.CELL, plot.bottom() * CityLayout.CELL);
            var category = plot.template().category();
            int variant = plot.template().variant();
            boolean industrial = category == CityLayout.Category.RESOURCE;
            boolean yard = industrial && (variant == 0 || variant == 6);
            boolean damaged = category == CityLayout.Category.HAZARD && (variant == 3 || variant == 6);
            if (yard || damaged) ground = ground.wing(front, Math.max(1, ground.depth(front) / 2), 0);
            List<Room> localRooms = new ArrayList<>();
            List<Stair> localStairs = new ArrayList<>();
            localRooms.add(ground);
            Room below = ground;
            Stair previous = null;
            for (int level = 1; level < storeys; level++) {
                int depth = below.depth(front);
                int setback = industrial || depth < 4 ? 1 : 2;
                Room above = below.wing(front, Math.max(1, depth - setback), level);
                List<World.UrbanProp> obstacles = below.level() == 0 ? placementObstacles(below, dressing) : List.of();
                Stair flight = fit(city, below, above, previous, obstacles, installedStairs.size());
                if (flight == null && above.depth(front) != depth) {
                    above = below.wing(front, depth, level);
                    flight = fit(city, below, above, previous, obstacles, installedStairs.size());
                }
                if (flight == null) break;
                localRooms.add(above);
                localStairs.add(flight);
                installedStairs.add(flight);
                below = above;
                previous = flight;
            }
            buildings.put(plot, new Building(List.copyOf(localRooms), List.copyOf(localStairs)));
            installedRooms.addAll(localRooms);
            for (Room room : localRooms) {
                int minX = (int)room.minX() / CityLayout.CELL, minY = (int)room.minY() / CityLayout.CELL;
                int maxX = (int)Math.ceil(room.maxX() / CityLayout.CELL);
                int maxY = (int)Math.ceil(room.maxY() / CityLayout.CELL);
                for (int x = minX; x < maxX; x++) for (int y = minY; y < maxY; y++)
                    footprint[room.level()][x][y] = room;
            }
        }
        rooms = List.copyOf(installedRooms);
        stairs = List.copyOf(installedStairs);
    }

    public List<Room> rooms() { return rooms; }
    public List<Stair> stairs() { return stairs; }

    List<Room> rooms(CityLayout.Plot plot) {
        Building building = buildings.get(plot);
        return building == null ? List.of() : building.rooms();
    }

    List<Stair> stairs(CityLayout.Plot plot) {
        Building building = buildings.get(plot);
        return building == null ? List.of() : building.stairs();
    }

    public Room roomAt(int level, double x, double y) {
        if (level < 0 || level >= footprint.length || !Double.isFinite(x) || !Double.isFinite(y) ||
            x < 0 || y < 0 || x >= World.SIZE || y >= World.SIZE) return null;
        Room room = footprint[level][(int)x / CityLayout.CELL][(int)y / CityLayout.CELL];
        return room != null && room.contains(x, y, 0) ? room : null;
    }

    public boolean supports(int level, double x, double y) {
        if (level == 0) return true; // Ground collision remains the existing tile/prop authority.
        Room room = roomAt(level, x, y);
        if (room == null || !room.contains(x, y, BODY_RADIUS + .015)) return false;
        for (Stair stair : stairs(room.plot())) {
            if (stair.lowerLevel() + 1 == level && stair.openingContains(x, y, BODY_RADIUS)) return false;
        }
        return true;
    }

    public boolean clearOnLevel(int level, double x, double y, double tx, double ty) {
        Room room = roomAt(level, x, y);
        if (room == null || room != roomAt(level, tx, ty)) return false;
        // A single convex room has solid perimeter walls. Open stair shafts
        // are empty volumes and do not occlude shots across the same room.
        return true;
    }

    /**
     * Resolve a short, swept horizontal move onto the matching stair or deck.
     * A caller only supplies horizontal intent; crossing a wall or entering a
     * flight above its treads from the side cannot select a different floor.
     */
    public Pose step(Pose from, double x, double y) {
        if (!Double.isFinite(x) || !Double.isFinite(y)) return null;
        if (from.stair() >= 0) {
            if (from.stair() >= stairs.size()) return null;
            Stair stair = stairs.get(from.stair());
            double along = stair.along(x, y);
            if (Math.abs(stair.across(x, y)) > STAIR_WIDTH / 2 - BODY_RADIUS) return null;
            if (along < 0) return deck(from.level(), x, y);
            if (along >= stair.run() + BODY_RADIUS) return deck(from.level() + 1, x, y);
            return new Pose(x, y, stair.elevationAt(along), stair.lowerLevel(), stair.id());
        }

        Room room = roomAt(from.level(), from.x(), from.y());
        if (room == null) room = roomAt(from.level(), x, y);
        if (room != null) for (Stair stair : stairs(room.plot())) {
            int lower = stair.lowerLevel();
            if (from.level() != lower && from.level() != lower + 1) continue;
            double start = stair.along(from.x(), from.y()), end = stair.along(x, y);
            double across = Math.abs(stair.across(x, y));
            boolean center = across <= STAIR_WIDTH / 2 - BODY_RADIUS;
            if (from.level() == lower) {
                if (start <= 0 && end >= 0 && center)
                    return new Pose(x, y, stair.elevationAt(end), lower, stair.id());
                if (end >= 0 && end < stair.run() + BODY_RADIUS && across < STAIR_WIDTH / 2 + BODY_RADIUS)
                    return null;
            } else if (start >= stair.run() + BODY_RADIUS - 1e-8 &&
                end < stair.run() + BODY_RADIUS && center) {
                return new Pose(x, y, stair.elevationAt(end), lower, stair.id());
            }
        }
        return deck(from.level(), x, y);
    }

    private Pose deck(int level, double x, double y) {
        return supports(level, x, y) ? new Pose(x, y, level * BAY, level, -1) : null;
    }

    static int frontage(CityLayout city, CityLayout.Plot plot) {
        return city.entrances(plot).stream().filter(CityLayout.Entrance::roadFacing)
            .findFirst().map(door -> door.side().ordinal()).orElseGet(() -> {
                var sides = city.frontages(plot);
                return sides.isEmpty() ? 0 : sides.get(0).side().ordinal();
            });
    }

    private static List<World.UrbanProp> placementObstacles(Room room, List<World.UrbanProp> dressing) {
        return dressing.stream().filter(World.UrbanProp::solid).filter(prop ->
            room.contains(prop.x(), prop.y(), -prop.radius())).toList();
    }

    private static Stair fit(CityLayout city, Room below, Room above, Stair previous,
                             List<World.UrbanProp> obstacles, int id) {
        int firstSide = below.maxX() - below.minX() >= below.maxY() - below.minY() ? 1 : 2;
        for (double run : new double[]{3.8, 3.2, 2.95}) {
            double spacing = run < 3.2 ? .125 : .25;
            for (int i = 0; i < 4; i++) {
                int side = (firstSide + i) % 4;
                for (double y = below.minY() + .5; y < below.maxY() - .5; y += spacing)
                    for (double x = below.minX() + .5; x < below.maxX() - .5; x += spacing) {
                        Stair stair = new Stair(id, below.plot(), below.level(), x, y, side, run);
                        if (fits(city, below, above, previous, obstacles, stair)) return stair;
                    }
            }
        }
        return null;
    }

    private static boolean fits(CityLayout city, Room below, Room above, Stair previous,
                                List<World.UrbanProp> obstacles, Stair stair) {
        double end = stair.run() + LANDING;
        double outer = STAIR_WIDTH / 2 + .06;
        for (double across : new double[]{-outer, outer}) {
            if (!below.contains(stair.worldX(-LANDING, across), stair.worldY(-LANDING, across), .09) ||
                !above.contains(stair.worldX(end, across), stair.worldY(end, across), BODY_RADIUS + .025) ||
                !above.contains(stair.worldX(HEADROOM_START, across), stair.worldY(HEADROOM_START, across), .09))
                return false;
        }
        double start = -LANDING - (below.level() == 0 ? BODY_RADIUS : 0);
        double lowerEnd = below.level() == 0 ? stair.run() : end;
        int samples = (int)Math.ceil((lowerEnd-start) / .12);
        for (int i = 0; i <= samples; i++) {
            double along = start + (lowerEnd - start) * i / samples;
            for (double across : new double[]{-outer, 0, outer}) {
                double x = stair.worldX(along, across), y = stair.worldY(along, across);
                if (!below.contains(x, y, .07)) return false;
                if (previous != null && (previous.openingContains(x, y, .2) ||
                    previous.upperLandingContains(x, y, .2))) return false;
                if (below.level() != 0) continue;
                if (city.tile((int)x, (int)y) != 0) return false;
                if (city.intersectsEntryApproach(below.plot(), x, y, 0)) return false;
                for (World.UrbanProp prop : obstacles) {
                    if (Math.hypot(x - prop.x(), y - prop.y()) < prop.radius() + BODY_RADIUS) return false;
                }
            }
        }
        return true;
    }
}
