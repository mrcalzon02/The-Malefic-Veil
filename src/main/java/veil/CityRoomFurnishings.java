package veil;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Seeded room compositions based on the actual floor and exact native furniture mesh bounds. */
final class CityRoomFurnishings {
    private static final String SHELF = "level_lived_shelf_worn";
    private static final String PANTRY = "level_lived_pantry_worn";
    private static final String TABLE = "level_lived_card_table_worn";
    private static final String BENCH = "level_workbench_worn";
    private static final String RADIATOR = "level_radiator_worn";
    private static final String CABINET = "level_electrical_bank_worn";
    private static final String BOILER = "level_boiler_modern_worn";
    private static final String PALLET = "pallet";
    private static final String SMALL_PALLET = "pallet-small";
    private static final double GRID = .5, AISLE_MARGIN = .60, PROP_MARGIN = .23;
    private static final int[] DX = {0, 1, 0, -1}, DZ = {1, 0, -1, 0};

    private enum Use {
        SHOP(List.of(TABLE, SHELF, PANTRY, SHELF, RADIATOR, TABLE, PANTRY),
            List.of(SHELF, TABLE, PANTRY, RADIATOR, SHELF, TABLE)),
        MARKET(List.of(SHELF, TABLE, PANTRY, PALLET, SHELF, TABLE, PANTRY),
            List.of(TABLE, SHELF, PANTRY, SHELF, TABLE, RADIATOR)),
        PHARMACY(List.of(SHELF, PANTRY, SHELF, TABLE, RADIATOR, PANTRY),
            List.of(SHELF, PANTRY, TABLE, RADIATOR, SHELF)),
        FREIGHT(List.of(BENCH, PALLET, CABINET, SMALL_PALLET, PALLET, BOILER, BENCH),
            List.of(BENCH, CABINET, SHELF, RADIATOR, SMALL_PALLET, BENCH)),
        WORKSHOP(List.of(BENCH, CABINET, BOILER, SMALL_PALLET, BENCH, RADIATOR, PALLET),
            List.of(BENCH, RADIATOR, CABINET, SHELF, SMALL_PALLET, BENCH));

        final List<String> ground, upper;
        Use(List<String> ground, List<String> upper) { this.ground = ground; this.upper = upper; }
    }

    private record Point(double x, double z) {}

    private record Box(double minX, double minZ, double maxX, double maxZ) {
        Box translate(double x, double z) { return new Box(minX + x, minZ + z, maxX + x, maxZ + z); }
        Box scale(double amount) { return new Box(minX * amount, minZ * amount, maxX * amount, maxZ * amount); }
        Box expand(double margin) { return new Box(minX - margin, minZ - margin, maxX + margin, maxZ + margin); }
        boolean contains(Point p) { return p.x() >= minX && p.x() <= maxX && p.z() >= minZ && p.z() <= maxZ; }
        boolean overlaps(Box other) {
            return minX < other.maxX && maxX > other.minX && minZ < other.maxZ && maxZ > other.minZ;
        }
    }

    private record Shape(double minimumY, double height, List<Box> headings) {}

    private CityRoomFurnishings() {}

    static List<World.UrbanProp> place(World world) {
        var result = new ArrayList<World.UrbanProp>();
        var shapes = new HashMap<String, Shape>();
        // Keep structural panels, floor tiles and the other thousands of scene instances out of the room scan.
        var clutter = world.urbanProps.stream().filter(p -> p.heightOffset() == 0 && clutter(p.model())).toList();
        for (var room : world.cityTraversal.rooms()) {
            Use use = use(room.plot().template().id());
            if (use != null) furnish(world, room, use, clutter, shapes, result);
        }
        return List.copyOf(result);
    }

    private static Use use(String template) {
        String kind = template.substring(template.indexOf('_', template.indexOf('_') + 1) + 1);
        return switch (kind) {
            case "barricaded-shop" -> Use.SHOP;
            case "abandoned-market" -> Use.MARKET;
            case "field-pharmacy" -> Use.PHARMACY;
            case "supply-depot", "freight-terminal" -> Use.FREIGHT;
            case "workshop" -> Use.WORKSHOP;
            default -> null;
        };
    }

    private static boolean clutter(String model) {
        return model.startsWith("detail-") || model.startsWith("scaffolding-") || model.startsWith("pallet")
            || model.equals("planks") || model.equals("truck-flat") || model.equals("wall-steps-type-a");
    }

    private static void furnish(World world, CityTraversal.Room room, Use use, List<World.UrbanProp> clutter,
                                Map<String, Shape> shapes, List<World.UrbanProp> result) {
        var forbidden = new ArrayList<Box>();
        var anchors = new ArrayList<Point>();
        if (room.level() == 0) {
            for (var door : world.city.entrances(room.plot())) {
                int side = door.side().ordinal();
                double depth = use == Use.FREIGHT ? 4.25 : 2.5;
                double halfWidth = door.width() / 2.0 + AISLE_MARGIN;
                forbidden.add(lane(door.x(), door.y(), side, -.65, depth, halfWidth));
                anchors.add(new Point(door.x() - DX[side] * 1.25, door.y() + DZ[side] * 1.25));
            }
            protectClutter(world, room, clutter, shapes, forbidden);
        }
        for (var stair : world.cityTraversal.stairs(room.plot())) {
            if (room.level() < stair.lowerLevel() || room.level() > stair.lowerLevel() + 1) continue;
            double access = room.level() == stair.lowerLevel() ? -.65 : stair.run() + .55;
            anchors.add(new Point(stair.worldX(access, 0), stair.worldY(access, 0)));
            double near = -.85, far = stair.run() + .95, side = CityTraversal.STAIR_WIDTH / 2 + .35;
            forbidden.add(box(stair.worldX(near, -side), stair.worldY(near, -side),
                stair.worldX(far, side), stair.worldY(far, side)));
        }
        for (World.Pickup item : world.pickups) {
            if (item.level != room.level() || !room.contains(item.x, item.y, 0)) continue;
            anchors.add(new Point(item.x, item.y));
            forbidden.add(box(item.x, item.y, item.x, item.y).expand(InteractionFocus.PICKUP_RADIUS + .25));
        }
        var field = new RoomPaths(world, room, anchors);
        if (field.aisles.isEmpty()) return;
        double area = (room.maxX() - room.minX()) * (room.maxY() - room.minY());
        long seed = World.mix(world.seed ^ (long)room.plot().x() << 32 ^ room.plot().y() * 0x9e3779b9L
            ^ room.level() * 0x7f4a7c15L);
        int cap = Math.min(7, 2 + (int)(area / 31) + (int)(seed & 1));
        int installed = 0;
        List<String> palette = room.level() == 0 ? use.ground : use.upper;
        for (int i = 0; i < palette.size() && installed < cap; i++) {
            String id = palette.get(i);
            Shape shape = shapes.computeIfAbsent(id, CityRoomFurnishings::shape);
            if (shape.height() > room.ceiling() - room.elevation() - .12) continue;
            if (placeOne(world, room, field, forbidden, id, shape, World.mix(seed + i * 31L), result)) installed++;
        }
    }

    private static Box lane(double x, double z, int side, double near, double far, double halfWidth) {
        return switch (side) {
            case 0 -> box(x - halfWidth, z + near, x + halfWidth, z + far);
            case 1 -> box(x - far, z - halfWidth, x - near, z + halfWidth);
            case 2 -> box(x - halfWidth, z - far, x + halfWidth, z - near);
            default -> box(x + near, z - halfWidth, x + far, z + halfWidth);
        };
    }

    private static Box box(double x, double z, double otherX, double otherZ) {
        return new Box(Math.min(x, otherX), Math.min(z, otherZ), Math.max(x, otherX), Math.max(z, otherZ));
    }

    private static void protectClutter(World world, CityTraversal.Room room, List<World.UrbanProp> clutter,
                                       Map<String, Shape> shapes, List<Box> forbidden) {
        for (var prop : clutter) if (room.contains(prop.x(), prop.y(), -3)) {
            Shape source = shapes.computeIfAbsent(prop.model(), CityRoomFurnishings::shape);
            int heading = Math.floorMod(Math.round(prop.heading() / (Math.PI / 2)), 4);
            Box occupied = source.headings().get(heading).scale(prop.scale()).translate(prop.x(), prop.y());
            forbidden.add(occupied);
        }
        for (double[] spawn : world.spawns) if (room.contains(spawn[0], spawn[1], -1))
            forbidden.add(box(spawn[0], spawn[1], spawn[0], spawn[1]).expand(1));
    }

    private static boolean placeOne(World world, CityTraversal.Room room, RoomPaths paths, List<Box> forbidden,
                                    String id, Shape shape, long seed, List<World.UrbanProp> result) {
        int firstSide = (int)(seed & 3);
        for (int band = 0; band < 2; band++) {
            // Perimeter storage first. A second band provides space between grounded partitions or for a table.
            double inset = (room.level() == 0 ? 1.27 : .27) + band * 1.20;
            for (int sideIndex = 0; sideIndex < 4; sideIndex++) {
                int side = (firstSide + sideIndex) % 4;
                Box offset = shape.headings().get(side);
                boolean northSouth = side % 2 == 0;
                double edgeStart = northSouth ? room.minX() : room.minY();
                double edgeEnd = northSouth ? room.maxX() : room.maxY();
                int seats = (int)((edgeEnd - edgeStart - 2) / .75) + 1;
                int firstSeat = Math.floorMod(seed >>> 5, seats);
                for (int i = 0; i < seats; i++) {
                    double along = edgeStart + 1 + ((firstSeat + i) % seats) * .75;
                    double x = northSouth ? along : side == 1 ? room.maxX() - inset - offset.maxX()
                        : room.minX() + inset - offset.minX();
                    double z = !northSouth ? along : side == 0 ? room.minY() + inset - offset.minZ()
                        : room.maxY() - inset - offset.maxZ();
                    Box bounds = offset.translate(x, z);
                    if (!room.contains(bounds.minX(), bounds.minZ(), .12)
                            || !room.contains(bounds.maxX(), bounds.maxZ(), .12)
                            || forbidden.stream().anyMatch(bounds.expand(PROP_MARGIN)::overlaps)
                            || !paths.allows(bounds) || !supported(world, room, bounds)) continue;
                    result.add(new World.UrbanProp(id, x, z, side * Math.PI / 2, 1, 0,
                        room.elevation() - shape.minimumY()));
                    forbidden.add(bounds);
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean supported(World world, CityTraversal.Room room, Box area) {
        int columns = Math.max(1, (int)Math.ceil((area.maxX() - area.minX()) / .25));
        int rows = Math.max(1, (int)Math.ceil((area.maxZ() - area.minZ()) / .25));
        for (int z = 0; z <= rows; z++) for (int x = 0; x <= columns; x++) {
            double px = area.minX() + (area.maxX() - area.minX()) * x / columns;
            double pz = area.minZ() + (area.maxZ() - area.minZ()) * z / rows;
            if (!free(world, room, px, pz)) return false;
        }
        return true;
    }

    private static boolean free(World world, CityTraversal.Room room, double x, double z) {
        return room.level() == 0 ? world.canWalk(x, z) : world.cityTraversal.supports(room.level(), x, z);
    }

    private static Shape shape(String model) {
        try {
            var mesh = CityFurniturePack.contains(model) ? CityFurniturePack.model(model) : GlbMesh.asset(model);
            float[] b = mesh.bounds();
            return new Shape(b[1], b[4] - b[1], List.of(
                new Box(b[0], b[2], b[3], b[5]), new Box(-b[5], b[0], -b[2], b[3]),
                new Box(-b[3], -b[5], -b[0], -b[2]), new Box(b[2], -b[3], b[5], -b[0])));
        } catch (IOException invalid) {
            throw new IllegalStateException("Cannot validate city furnishing " + model, invalid);
        }
    }

    /** Baseline floor graph. Reserve a continuous aisle from the entry to each reachable destination. */
    private static final class RoomPaths {
        final List<Point> grid = new ArrayList<>(), aisles = new ArrayList<>();
        final int[] parent;

        RoomPaths(World world, CityTraversal.Room room, List<Point> anchors) {
            int width = (int)((room.maxX() - room.minX()) / GRID);
            int depth = (int)((room.maxY() - room.minY()) / GRID);
            var walkable = new boolean[width * depth];
            parent = new int[walkable.length];
            Arrays.fill(parent, -1);
            for (int row = 0; row < depth; row++) for (int col = 0; col < width; col++) {
                var point = new Point(room.minX() + (col + .5) * GRID, room.minY() + (row + .5) * GRID);
                walkable[grid.size()] = free(world, room, point.x(), point.z());
                grid.add(point);
            }
            var center = new Point((room.minX() + room.maxX()) / 2, (room.minY() + room.maxY()) / 2);
            int root = anchors.isEmpty() ? -1 : closest(anchors.get(0), walkable, 2);
            if (root < 0) root = closest(center, walkable, 4);
            if (root < 0) return;
            parent[root] = root;
            var queue = new ArrayDeque<Integer>();
            queue.add(root);
            while (!queue.isEmpty()) {
                int at = queue.removeFirst();
                int col = at % width, row = at / width;
                for (int side = 0; side < 4; side++) {
                    int nextCol = col + DX[side], nextRow = row + DZ[side];
                    if (nextCol < 0 || nextCol >= width || nextRow < 0 || nextRow >= depth) continue;
                    int next = nextRow * width + nextCol;
                    if (walkable[next] && parent[next] < 0) {
                        parent[next] = at;
                        queue.add(next);
                    }
                }
            }
            boolean[] reachable = new boolean[walkable.length];
            for (int i = 0; i < reachable.length; i++) reachable[i] = parent[i] >= 0;
            savePath(closest(center, reachable, 4));
            for (Point anchor : anchors) savePath(closest(anchor, reachable, 1.5));
            if (aisles.isEmpty()) aisles.add(grid.get(root));
        }

        private void savePath(int node) {
            while (node >= 0 && !aisles.contains(grid.get(node))) {
                aisles.add(grid.get(node));
                node = parent[node];
            }
        }

        private int closest(Point target, boolean[] include, double range) {
            double best = range * range;
            int index = -1;
            for (int i = 0; i < grid.size(); i++) {
                if (!include[i]) continue;
                Point point = grid.get(i);
                double dx = point.x() - target.x(), dz = point.z() - target.z();
                double distance = dx * dx + dz * dz;
                if (distance < best) {
                    best = distance;
                    index = i;
                }
            }
            return index;
        }

        boolean allows(Box prop) {
            if (aisles.stream().anyMatch(prop.expand(AISLE_MARGIN)::contains)) return false;
            Box near = prop.expand(1.25);
            for (int i = 0; i < grid.size(); i++)
                if (parent[i] >= 0 && near.contains(grid.get(i))) return true;
            return false;
        }
    }
}
