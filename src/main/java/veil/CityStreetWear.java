package veil;

import java.util.ArrayList;
import java.util.List;

/** Render-only street wear. The host keeps its original props, collision, and loot IDs. */
public final class CityStreetWear {
    public enum Zone { GUTTER, TRAVEL_LANE, NEGLECTED_LOT, PARK_EDGE, BIN_SIDE }

    /** Half dimensions describe the full rotated support footprint in world metres. */
    public record Placement(String model, Zone zone, double x, double y, double heading,
                            double scale, double halfWidth, double halfLength) {
        UrbanScene.ModelInstance instance() {
            return new UrbanScene.ModelInstance(model, x, y, heading, scale);
        }

        double radius() { return Math.hypot(halfWidth, halfLength); }
    }

    public record Plan(List<Placement> sourceProps, List<Placement> candidates) {
        private static final Plan EMPTY = new Plan(List.of(), List.of());
    }

    private record Part(String model, double width, double length) {
        Placement place(Zone zone, double x, double y, double heading, double scale) {
            return new Placement(model, zone, x, y, heading, scale,
                width * scale / 2, length * scale / 2);
        }
    }

    private static final Part DIRT = new Part("ground-splat-dirt", 2.30, 1.45);
    private static final Part GRAVEL = new Part("ground-splat-gravel", 2.40, 1.32);
    private static final Part RUBBLE = new Part("ground-splat-rubble", 1.50, 1.18);
    private static final Part TRASH = new Part("ground-splat-trash", 1.83, 1.03);
    private static final Part LEAVES = new Part("ground-splat-leaves", 2.05, 1.00);
    private static final Part OIL = new Part("ground-splat-oil-tire", 2.35, 1.24);
    // These envelopes include the split bag's spill. Its exported model is already metre-scale.
    private static final Part[] BAGS = {
        new Part("city-garbage-bag-upright", .70, .70),
        new Part("city-garbage-bag-slumped", .85, .85),
        new Part("city-garbage-bag-split", 1.10, 1.10)
    };
    private static final Part[] LICENSED_RUBBLE = {
        new Part("detail-bricks-type-a", .572, .536),
        new Part("detail-bricks-type-b", .646, .428),
        new Part("planks", 1.132, .572)
    };
    private static final int[] DX = {0, 1, 0, -1};
    private static final int[] DY = {-1, 0, 1, 0};
    private static final double QUARTER = Math.PI / 2;
    private static final double SPAWN_RADIUS = 5.0;
    private static final double AVOID_PROP = .18;

    private CityStreetWear() {}

    public static Plan generate(World world) {
        if (world.city.version() != CityLayout.Version.FRONTAGE) return Plan.EMPTY;
        var placement = new Scatter(world);
        placeRoads(world, placement);
        placeLots(world, placement);
        placeBags(world, placement);
        return new Plan(List.copyOf(placement.sourceProps), List.copyOf(placement.candidates));
    }

    private static void placeRoads(World world, Scatter placement) {
        for (var road : world.city.roadTiles()) {
            var seed = hash(world.seed, road.x(), road.y(), 0);
            double cx = (road.x() + .5) * CityLayout.CELL;
            double cy = (road.y() + .5) * CityLayout.CELL;
            for (int side = 0; side < DX.length; side++) {
                long roll = World.mix(seed + 17L * side);
                if ((road.connections() & (1 << side)) != 0 || (roll & 7) >= 3) continue;
                double along = unit(roll, 12) * 2.85 - 1.425;
                double outward = CityLayout.CELL * .5 - .85;
                double x = cx + DX[side] * outward - DY[side] * along;
                double y = cy + DY[side] * outward + DX[side] * along;
                double heading = side * QUARTER;
                Part decal = switch ((int)(roll >>> 32) & 3) {
                    case 0 -> DIRT;
                    case 1 -> GRAVEL;
                    case 2 -> LEAVES;
                    default -> TRASH;
                };
                placement.tryCandidate(decal.place(Zone.GUTTER, x, y, heading, .76 + unit(roll, 23) * .23));

                // Separate low Kenney rubble from the decal. Existing source models
                // are served through the same renderer and never gain a collider.
                if ((roll & 31) == 0) {
                    double shift = along < 0 ? 1.55 : -1.55;
                    Part debris = LICENSED_RUBBLE[Math.floorMod(roll >>> 34, 3)];
                    placement.trySource(debris.place(Zone.GUTTER, x - DY[side] * shift,
                        y + DX[side] * shift, heading, .74 + .2 * unit(roll, 27)));
                }
            }

            // Tire and oil marks follow straight streets. Keep live raised clutter off their travel lanes.
            if ((seed & 15) == 0 && (road.connections() == 5 || road.connections() == 10)) {
                double heading = road.connections() == 5 ? QUARTER : 0;
                double across = (seed & 16) == 0 ? -.76 : .76;
                placement.tryCandidate(OIL.place(Zone.TRAVEL_LANE, cx - Math.sin(heading) * across,
                    cy + Math.cos(heading) * across, heading, .90 + .17 * unit(seed, 23)));
            }
        }
    }

    private static void placeLots(World world, Scatter placement) {
        for (var plot : world.city.plots()) {
            CityLayout.Category category = plot.template().category();
            if (category == CityLayout.Category.SAFE) continue;
            double x0 = plot.x() * CityLayout.CELL, y0 = plot.y() * CityLayout.CELL;
            double x1 = plot.right() * CityLayout.CELL, y1 = plot.bottom() * CityLayout.CELL;
            int cells = plot.template().footprint().width() * plot.template().footprint().height();
            int attempts = Math.min(7, 3 + cells);
            int limit = category == CityLayout.Category.HAZARD ? 3 : 2;
            int accepted = 0;
            for (int i = 0; i < attempts && accepted < limit; i++) {
                long roll = hash(world.seed, plot.x(), plot.y(), 70 + i);
                double x = x0 + 1.4 + unit(roll, 10) * (x1 - x0 - 2.8);
                double y = y0 + 1.4 + unit(roll, 30) * (y1 - y0 - 2.8);
                double heading = (roll & 3) * QUARTER;
                Part decal = switch (category) {
                    case HAZARD -> (roll & 4) == 0 ? RUBBLE : GRAVEL;
                    case OPEN -> (roll & 4) == 0 ? LEAVES : DIRT;
                    case RESOURCE -> (roll & 4) == 0 ? TRASH : GRAVEL;
                    case SAFE -> throw new IllegalStateException("Safe lots do not receive neglected wear");
                };
                Zone zone = category == CityLayout.Category.OPEN ? Zone.PARK_EDGE : Zone.NEGLECTED_LOT;
                if (!placement.tryCandidate(decal.place(zone, x, y, heading, .68 + .26 * unit(roll, 44))))
                    continue;
                accepted++;
                if (i <= 2 && category != CityLayout.Category.OPEN) {
                    Part debris = LICENSED_RUBBLE[Math.floorMod(roll >>> 36, 3)];
                    // Move a small mesh pile off the marked patch and keep it beside the disturbed ground.
                    double distance = 1.30 + unit(roll, 44) * .28;
                    double sign = (roll & 8) == 0 ? -1 : 1;
                    placement.trySource(debris.place(zone, x + Math.cos(heading) * distance * sign,
                        y + Math.sin(heading) * distance * sign, heading, .71 + .2 * unit(roll, 42)));
                }
            }
        }
    }

    private static void placeBags(World world, Scatter placement) {
        for (var prop : world.urbanProps) {
            if (prop.radius() <= 0 || !prop.model().equals("detail-dumpster-closed")) continue;
            long roll = hash(world.seed, (int)(prop.x() * 16), (int)(prop.y() * 16), 456);
            if ((roll & 3) >= 2) continue;
            Part bag = BAGS[Math.floorMod(roll >>> 30, BAGS.length)];
            for (int i = 0; i < 4; i++) {
                double heading = ((roll >>> 9) & 3) * QUARTER + i * QUARTER;
                double distance = prop.radius() + Math.hypot(bag.width(), bag.length()) / 2 + .22;
                double x = prop.x() + Math.cos(heading) * distance;
                double y = prop.y() + Math.sin(heading) * distance;
                if (placement.tryCandidate(bag.place(Zone.BIN_SIDE, x, y, heading, 1))) break;
            }
        }
    }

    private static long hash(long seed, int x, int y, int salt) {
        return World.mix(seed ^ (long)x * 0x9e3779b97f4a7c15L ^ (long)y * 0x632be59bd9b4e019L
            ^ (salt + 1L) * 0x82251d3aff4ccd13L);
    }

    private static double unit(long roll, int shift) { return ((roll >>> shift) & 1023) / 1024.0; }

    private static final class Scatter {
        final World world;
        final List<World.UrbanProp> obstacles;
        final List<Placement> sourceProps = new ArrayList<>();
        final List<Placement> candidates = new ArrayList<>();

        Scatter(World world) {
            this.world = world;
            obstacles = world.urbanProps.stream().filter(World.UrbanProp::solid).toList();
        }

        boolean tryCandidate(Placement p) { return place(p, candidates); }

        boolean trySource(Placement p) { return place(p, sourceProps); }

        private boolean place(Placement p, List<Placement> target) {
            if (!supported(p)) return false;
            for (double[] spawn : world.spawns) {
                if (Math.hypot(p.x() - spawn[0], p.y() - spawn[1]) < SPAWN_RADIUS + p.radius())
                    return false;
            }
            for (var plot : world.city.plots()) {
                if (world.city.intersectsEntryApproach(plot, p.x(), p.y(), p.radius())) return false;
            }
            for (var prop : obstacles) {
                if (Math.hypot(p.x() - prop.x(), p.y() - prop.y()) < AVOID_PROP + p.radius() + prop.radius())
                    return false;
            }
            if (overlaps(p, candidates) || overlaps(p, sourceProps)) return false;
            target.add(p);
            return true;
        }

        private boolean supported(Placement p) {
            // All yaw values are quarter-turns. The transformed card/mesh bounds are axis aligned.
            double c = Math.abs(Math.cos(p.heading())), s = Math.abs(Math.sin(p.heading()));
            double dx = c * p.halfWidth() + s * p.halfLength();
            double dy = s * p.halfWidth() + c * p.halfLength();
            int x0 = (int)Math.floor(p.x() - dx), x1 = (int)Math.floor(p.x() + dx);
            int y0 = (int)Math.floor(p.y() - dy), y1 = (int)Math.floor(p.y() + dy);
            for (int x = x0; x <= x1; x++) {
                for (int y = y0; y <= y1; y++) {
                    if (world.city.tile(x, y) != 0) return false;
                    if (p.zone() == Zone.GUTTER || p.zone() == Zone.TRAVEL_LANE) {
                        if (!world.city.road(x / CityLayout.CELL, y / CityLayout.CELL)) return false;
                    }
                }
            }
            return true;
        }

        private boolean overlaps(Placement p, List<Placement> known) {
            for (Placement q : known) {
                double radius = p.radius() + q.radius() + .10;
                if (Math.abs(p.x() - q.x()) >= radius || Math.abs(p.y() - q.y()) >= radius) continue;
                if (Math.hypot(p.x() - q.x(), p.y() - q.y()) < radius) return true;
            }
            return false;
        }
    }
}
