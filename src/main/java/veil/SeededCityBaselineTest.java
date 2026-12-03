package veil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** CPU acceptance against the same assembled City A models and authority used in ordinary play. */
public final class SeededCityBaselineTest {
    private static final long[] SEEDS = {
        20261020L, 42, 0, 1, -1, 567, 887766, 57113, -73, 11407,
        20261130L, 20261203L, 3398012L, -4801983L, 1234567891011L,
        0x7f123ab459de0L, -0x341286665eL, Long.MIN_VALUE + 117L,
        Long.MAX_VALUE - 912L, 8675309
    };
    private static final int[] DX = {0, 1, 0, -1};
    private static final int[] DY = {-1, 0, 1, 0};
    private static final double STEP = .125;
    private static final double STAIR_START = -.375;
    private static final double LANDING = .31;

    private record Point(double x, double y) {}
    private record Bay(int x, int y, int level) {}
    private record Flight(double x, double y, double heading, double elevation) {}
    private record Route(CityTraversal.Stair stair, List<Point> ground) {}
    private record Evidence(int rooms, int decks, int stairs, int walkSteps, String digest) {}

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static void fingerprintRecords(MessageDigest digest, Iterable<?> rows) {
        for (Object row : rows) {
            digest.update(row.toString().getBytes(StandardCharsets.UTF_8));
            digest.update((byte)'\n');
        }
        digest.update((byte)0);
    }

    private static String fingerprint(World world) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (int x = 0; x < World.SIZE; x++)
            for (int y = 0; y < World.SIZE; y++) digest.update((byte)world.tile(x, y));
        fingerprintRecords(digest, world.city.roadTiles());
        fingerprintRecords(digest, world.city.plots());
        for (var plot : world.city.plots()) fingerprintRecords(digest, world.city.entrances(plot));
        fingerprintRecords(digest, world.cityTraversal.rooms());
        fingerprintRecords(digest, world.cityTraversal.stairs());
        fingerprintRecords(digest, world.urbanProps);
        return HexFormat.of().formatHex(digest.digest());
    }

    private static Point stairPoint(CityTraversal.Stair stair, double along, double across) {
        return new Point(stair.worldX(along, across), stair.worldY(along, across));
    }

    private static Bay bay(Point p, int level) {
        return new Bay((int)Math.floor(p.x / CityLayout.SECTION), (int)Math.floor(p.y / CityLayout.SECTION), level);
    }

    private static double cross(double ax, double az, double bx, double bz, double x, double z) {
        return (bx - ax) * (z - az) - (bz - az) * (x - ax);
    }

    /** Probe actual re-used runtime triangles, independently of the shaft/cut IDs. */
    private static boolean deckTopAt(UrbanScene scene, Map<Bay, UrbanScene.ModelInstance> decks,
                                     Point point, int level) {
        var deck = decks.get(bay(point, level));
        if (deck == null) return false;
        double x = (point.x - deck.x()) / deck.scale();
        double z = (point.y - deck.y()) / deck.scale();
        double top = (level * CityLayout.SECTION - deck.heightOffset()) / deck.scale();
        for (var face : scene.models().get(deck.model()).triangles()) {
            if (Math.abs(face.ay() - top) > 1e-5 || Math.abs(face.by() - top) > 1e-5
                || Math.abs(face.cy() - top) > 1e-5) continue;
            double a = cross(face.ax(), face.az(), face.bx(), face.bz(), x, z);
            double b = cross(face.bx(), face.bz(), face.cx(), face.cz(), x, z);
            double c = cross(face.cx(), face.cz(), face.ax(), face.az(), x, z);
            if (a >= -1e-6 && b >= -1e-6 && c >= -1e-6 || a <= 1e-6 && b <= 1e-6 && c <= 1e-6)
                return true;
        }
        return false;
    }

    private static Map<Bay, UrbanScene.ModelInstance> meshChecks(World world, UrbanScene scene) {
        var decks = new HashMap<Bay, UrbanScene.ModelInstance>();
        var flights = new HashMap<Flight, UrbanScene.ModelInstance>();
        for (var item : scene.instances()) {
            if (CityStructures.isDeck(item.model())) {
                double height = item.heightOffset() + scene.models().get(item.model()).bounds()[4] * item.scale();
                int level = (int)Math.round(height / CityLayout.SECTION);
                check(item.heading() == 0 && height > 0 && Math.abs(height - level * CityLayout.SECTION) < 1e-5,
                    "Unaligned rendered deck: " + item);
                check(decks.put(bay(new Point(item.x(), item.y()), level), item) == null, "Duplicate rendered deck bay");
            }
            if (CityStructures.isStair(item.model())) {
                var key = new Flight(item.x(), item.y(), item.heading(), item.heightOffset());
                check(flights.put(key, item) == null, "Duplicated stair instance");
            }
        }
        check(flights.size() == world.cityTraversal.stairs().size(), "Renderer and authority have different stair counts");
        for (var room : world.cityTraversal.rooms()) {
            for (double x = room.minX() + 1.5; x < room.maxX(); x += CityLayout.SECTION)
                for (double y = room.minY() + 1.5; y < room.maxY(); y += CityLayout.SECTION) {
                    Bay key = bay(new Point(x, y), room.level() + 1);
                    var ceiling = decks.get(key);
                    check(ceiling != null && UrbanScene.isRoof(ceiling), "Room has no rendered ceiling: " + room);
                    if (room.level() != 0) {
                        var floor = decks.get(bay(new Point(x, y), room.level()));
                        check(floor != null && floor.model().contains("-floor"), "Upper room has no matching floor: " + room);
                    }
                }
        }
        for (var stair : world.cityTraversal.stairs()) {
            var key = new Flight(stair.x(), stair.y(), stair.heading(), stair.lowerElevation());
            var instance = flights.get(key);
            check(instance != null && instance.scale() == 1, "Authority stair is missing its rendered module: " + stair);
            GlbMesh mesh = scene.models().get(instance.model());
            var bounds = mesh.bounds();
            check(mesh.triangleCount() > 16 && Math.abs(bounds[5] - stair.run()) < .002,
                "Stair treads do not span the authoritative run: " + stair);
            int upper = stair.lowerLevel() + 1;
            for (double along : new double[]{CityTraversal.HEADROOM_START + .12, stair.run() / 2, stair.run() - .12}) {
                for (double across : new double[]{-.32, 0, .32}) {
                    Point shaft = stairPoint(stair, along, across);
                    check(!world.cityTraversal.supports(upper, shaft.x, shaft.y),
                        "Collision permits standing in a stair hole: " + stair);
                    check(!deckTopAt(scene, decks, shaft, upper), "Solid visual deck covers a stair shaft: " + stair);
                }
            }
            Point landing = stairPoint(stair, stair.run() + LANDING, 0);
            check(deckTopAt(scene, decks, landing, upper), "Top stair landing lacks rendered support: " + stair);
            check(world.cityTraversal.supports(upper, landing.x, landing.y),
                "Top stair landing lacks host collision support: " + stair);
        }
        return decks;
    }

    private static void traceStair(World world, CityTraversal.Stair stair) {
        Point lower = stairPoint(stair, STAIR_START, 0);
        int floor = stair.lowerLevel();
        var pose = new CityTraversal.Pose(lower.x, lower.y, stair.lowerElevation(), floor, -1);
        double top = stair.run() + LANDING;
        int steps = (int)Math.ceil((top - STAIR_START) / .08);
        boolean usedStair = false;
        for (int direction : new int[]{1, -1}) {
            for (int tick = 1; tick <= steps; tick++) {
                double fraction = (direction == 1 ? tick : steps - tick) / (double)steps;
                Point point = stairPoint(stair, STAIR_START + (top - STAIR_START) * fraction, 0);
                var next = world.cityTraversal.step(pose, point.x, point.y);
                check(next != null, "Stair transition rejected at " + point + ": " + stair);
                check((next.elevation() - pose.elevation()) * direction >= -1e-6,
                    "Stair elevation reversed while moving toward the landing: " + stair);
                if (next.stair() >= 0) {
                    usedStair = true;
                    check(next.stair() == stair.id(), "Transition selected an unrelated stair");
                }
                pose = next;
            }
            int level = direction == 1 ? floor + 1 : floor;
            check(pose.level() == level && pose.stair() < 0
                    && Math.abs(pose.elevation() - level * CityLayout.SECTION) < 1e-6,
                "Stair never reached its stable floor: " + stair);
        }
        check(usedStair, "Deck-to-deck move did not traverse a staircase");
    }

    private static boolean groundOpen(ArenaSystems host, Point p, List<Vehicles.State> cars) {
        if (!host.world.canWalk(p.x,p.y)) return false;
        for (var car : cars)
            if (car.hp() > 0 && Math.hypot(car.x()-p.x, car.y()-p.y) < .91) return false;
        return true;
    }

    /** Find a player-width route in an adjacent road strip and the actual lot interior. */
    private static List<Point> groundRoute(ArenaSystems host, CityTraversal.Stair stair, CityLayout.Entrance door) {
        int side = door.side().ordinal(), cell = CityLayout.CELL;
        int x0 = stair.plot().x() * cell - 1, y0 = stair.plot().y() * cell - 1;
        int columns = (int)((stair.plot().right() * cell + 1 - x0) / STEP) + 1;
        int rows = (int)((stair.plot().bottom() * cell + 1 - y0) / STEP) + 1;
        Point start = new Point(door.x() + DX[side] * .75, door.y() + DY[side] * .75);
        Point end = stairPoint(stair, STAIR_START, 0);
        var cars = host.vehicles.states();
        if (!groundOpen(host,start,cars) || !groundOpen(host,end,cars)) return List.of();
        int first = index(start,x0,y0,columns), goal = index(end,x0,y0,columns);
        int[] previous = new int[columns * rows], queue = new int[columns * rows];
        Arrays.fill(previous, -1);
        int read = 0, write = 0;
        queue[write++] = first;
        previous[first] = first;
        while (read < write && previous[goal] < 0) {
            int from = queue[read++], x = from % columns, y = from / columns;
            Point point = point(from,x0,y0,columns);
            for (int d = 0; d < 4; d++) {
                int nx = x + DX[d], ny = y + DY[d], to = ny * columns + nx;
                if (nx < 0 || ny < 0 || nx >= columns || ny >= rows || previous[to] >= 0) continue;
                Point next = point(to,x0,y0,columns);
                Point middle = new Point((point.x + next.x) / 2, (point.y + next.y) / 2);
                if (!groundOpen(host,next,cars) || !groundOpen(host,middle,cars)) continue;
                var pose = new CityTraversal.Pose(point.x,point.y,0,0,-1);
                var result = host.world.cityTraversal.step(pose,next.x,next.y);
                if (result == null || result.stair() >= 0) continue;
                previous[to] = from;
                queue[write++] = to;
            }
        }
        if (previous[goal] < 0) return List.of();
        var path = new ArrayList<Point>();
        for (int at = goal; ; at = previous[at]) {
            path.add(point(at,x0,y0,columns));
            if (at == first) break;
        }
        Collections.reverse(path);
        return path;
    }

    private static int index(Point p,int x0,int y0,int columns) {
        return (int)Math.round((p.y-y0)/STEP) * columns + (int)Math.round((p.x-x0)/STEP);
    }
    private static Point point(int index,int x0,int y0,int columns) {
        return new Point(x0 + index % columns * STEP, y0 + index / columns * STEP);
    }

    private static Route route(ArenaSystems host, CityLayout.Category category) {
        for (var stair : host.world.cityTraversal.stairs()) {
            if (stair.lowerLevel() != 0 || stair.plot().template().category() != category) continue;
            for (var door : host.world.city.entrances(stair.plot())) {
                if (!door.roadFacing()) continue;
                var path = groundRoute(host,stair,door);
                if (!path.isEmpty()) return new Route(stair,path);
            }
        }
        throw new AssertionError("No walkable road-to-stair route for " + category);
    }

    private static void move(ArenaSystems host,ArenaSystems.Player player,Point to) {
        double aim = Math.atan2(to.y-player.y,to.x-player.x);
        check(host.move(player.id,to.x,to.y,aim,0), "Host rejected " + player.walkingPose() + " -> " + to);
    }

    private static int walk(ArenaSystems host, ArenaSystems.Player player, Route route) {
        var stair = route.stair;
        var path = route.ground;
        Point street = path.get(0);
        player.x = street.x;
        player.y = street.y;
        player.resetWalkingPose();
        for (int i = 1; i < path.size(); i++) move(host,player,path.get(i));
        double end = stair.run() + LANDING;
        int steps = (int)Math.ceil((end - STAIR_START) / STEP);
        for (int i = 1; i <= steps; i++)
            move(host,player,stairPoint(stair,STAIR_START + (end - STAIR_START) * i / steps,0));
        check(player.walkingPose().level() == 1 && player.walkingPose().stair() < 0
              && host.world.cityTraversal.roomAt(1,player.x,player.y).plot().equals(stair.plot()),
            "Host failed to reach the intended upper room");
        for (int i = 1; i <= 4; i++) move(host,player,stairPoint(stair,end,i * STEP));
        for (int i = 3; i >= 0; i--) move(host,player,stairPoint(stair,end,i * STEP));
        for (int i = steps - 1; i >= 0; i--)
            move(host,player,stairPoint(stair,STAIR_START + (end - STAIR_START) * i / steps,0));
        for (int i = path.size() - 2; i >= 0; i--) move(host,player,path.get(i));
        check(player.onGround() && host.world.city.road((int)player.x / CityLayout.CELL,
              (int)player.y / CityLayout.CELL) && player.x == street.x && player.y == street.y,
            "Round trip did not return to the original street on ground level");
        return 2 * (path.size() - 1 + steps) + 8;
    }

    private static Evidence test(long seed) throws Exception {
        var host = new ArenaSystems(seed, false, CityLayout.Version.FRONTAGE);
        var world = host.world;
        String digest = fingerprint(world);
        check(digest.equals(fingerprint(new World(seed, CityLayout.Version.FRONTAGE))),
            "Same seed generated different lots, floors, routes or placements");
        var scene = new UrbanScene(world);
        KenneyCityAssemblyTest.verify(world,scene,true);
        var decks = meshChecks(world,scene);
        for (var stair : world.cityTraversal.stairs()) traceStair(world,stair);
        var player = host.join(1);
        int steps = walk(host,player,route(host,CityLayout.Category.SAFE))
            + walk(host,player,route(host,CityLayout.Category.RESOURCE));
        return new Evidence(world.cityTraversal.rooms().size(),decks.size(),
            world.cityTraversal.stairs().size(),steps,digest);
    }

    public static void main(String[] args) throws Exception {
        Set<String> layouts = new HashSet<>();
        int stairs = 0, decks = 0, rooms = 0, steps = 0;
        for (long seed : SEEDS) {
            try {
                Evidence proof = test(seed);
                check(layouts.add(proof.digest), "Different seeds produced the same assembled city");
                decks += proof.decks;
                rooms += proof.rooms;
                stairs += proof.stairs;
                steps += proof.walkSteps;
                System.out.printf("PASS seeded City A seed=%d rooms=%d decks=%d stairs=%d hostSteps=%d sha256=%s%n",
                    seed,proof.rooms,proof.decks,proof.stairs,proof.walkSteps,proof.digest);
            } catch (AssertionError | IOException failure) {
                throw new AssertionError("Seed " + seed + " failed normal City A assembly/traversal", failure);
            }
        }
        System.out.printf("PASS SEEDED_CITY_BASELINE seeds=%d rooms=%d decks=%d stairs=%d roundTrips=%d hostSteps=%d%n",
            layouts.size(),rooms,decks,stairs,2*layouts.size(),steps);
    }
}
