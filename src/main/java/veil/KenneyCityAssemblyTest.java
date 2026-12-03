package veil;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import javax.imageio.ImageIO;

/** Check runtime source placement, walkable doors, modular walls and supported upper bays. */
public final class KenneyCityAssemblyTest {
    private static final int[] DX = {0, 1, 0, -1};
    private static final int[] DY = {-1, 0, 1, 0};
    private static final long SEED = 20261020L;

    private record Face(int solidX, int solidY, int side) {}
    private record Bay(double x, double y) {}
    private record LevelBay(Bay bay, int level) {}

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static long key(int x, int y) { return ((long)x << 32) | (y & 0xffffffffL); }

    public static void main(String[] args) throws Exception {
        var legacy = new World(SEED);
        verify(legacy, new UrbanScene(legacy), false);
        var city = new World(SEED, CityLayout.Version.FRONTAGE);
        var scene = new UrbanScene(city);
        verify(city, scene, true);
        verifyStreetWear(legacy, city, scene);
        Path review = Path.of("build/test-visuals");
        Files.createDirectories(review);
        if (Arrays.asList(args).contains("--dump-runtime"))
            writeRuntime(review.resolve("city-runtime-placements.json"), city, scene);
        screenshot(review.resolve("kenney-assembled-city.png"), scene);
    }

    static void verify(World world, UrbanScene scene, boolean frontage) throws IOException {
        var source = KenneyAssetPack.load().modelNames();
        var vehicles = GGBotCarPack.available() ? GGBotCarPack.required().names() : Set.<String>of();
        Set<Face> exteriorAndInterior = new HashSet<>();
        Set<LevelBay> decks = new HashSet<>();
        Set<LevelBay> terraces = new HashSet<>();
        var upperWalls = new java.util.ArrayList<World.UrbanProp>();
        var macroGround = new HashMap<Long, Integer>();
        var glazingFreeEntrances = new HashSet<Bay>();
        int roads = 0, lintels = 0, colliders = 0;
        for (var prop : world.urbanProps) {
            String model = prop.model();
            boolean panel = CityStructures.isPanel(model);
            boolean window = CityStructures.isUpperWindow(model);
            check(panel || window || CityStructures.isDeck(model) || CityStructures.isStair(model) ||
                source.contains(model + ".glb") || vehicles.contains(model),
                "Unverified source geometry: " + model);
            check(!model.equals("wall-type-b"), "A fence was used as a building facade");
            if (prop.radius() > 0) colliders++;
            if (model.startsWith("road-asphalt-") && prop.scale() == 1) roads++;
            if (prop.scale() == 1 && prop.heightOffset() == 0
                && (model.equals("grass") || model.startsWith("road-"))) {
                macroGround.merge(key((int)(prop.x() / CityLayout.CELL),
                    (int)(prop.y() / CityLayout.CELL)), 1, Integer::sum);
            }
            if (window || panel && prop.heightOffset() > 0) {
                check(prop.scale() == CityStructures.BAY && (prop.heightOffset() == 3 || prop.heightOffset() == 6),
                    "Upper wall must stay on the three-metre assembly grid");
                upperWalls.add(prop);
            }
            if (panel && prop.heightOffset() == 0) {
                check(prop.scale() == 3,
                    "Wall does not match the 3 m assembly bay");
                String[] parts = model.split("-");
                boolean doorway = parts[3].equals("door");
                int mask = parts.length == 5 ? Integer.parseInt(parts[4]) :
                    doorway ? 5 : Integer.parseInt(parts[3]);
                if (doorway) {
                    lintels++;
                    glazingFreeEntrances.add(new Bay(prop.x(), prop.y()));
                }
                for (int column = 0; column < 3; column++) {
                    if ((mask & (1 << column)) == 0) continue;
                    int side = (int)Math.round(prop.heading() / (Math.PI / 2));
                    int local = side < 2 ? column - 1 : 1 - column;
                    int x = (int)Math.floor(prop.x() - DX[side] * .5 + (side % 2 == 0 ? local : 0));
                    int y = (int)Math.floor(prop.y() - DY[side] * .5 + (side % 2 == 1 ? local : 0));
                    check(world.city.tile(x, y) != 0 && world.city.tile(x + DX[side], y + DY[side]) == 0,
                        "Wall span overlaps walkable space or backs onto a solid neighbour");
                    check(exteriorAndInterior.add(new Face(x, y, side)), "Duplicated wall face");
                }
            }
            if (CityStructures.isDeck(model)) {
                double top = sectionTop(scene, prop);
                int level = (int)Math.round(top / 3);
                check(level >= 1 && level <= 3 && Math.abs(top - level * 3) < 1e-6 && prop.scale() == 3,
                    "The roof deck misses the next storey");
                check(decks.add(new LevelBay(new Bay(prop.x(), prop.y()), level)), "Overlaid roof decks");
            }
            if (model.equals("wall-a-open") || model.equals("wall-b-open")) {
                check(prop.heightOffset() == 3 && prop.scale() == 3,
                    "Source terrace must stay whole and sit on its roof");
                check(terraces.add(new LevelBay(new Bay(prop.x(), prop.y()), 1)), "Duplicate terrace");
            }
        }
        for (LevelBay deck : decks) if (deck.level() > 1)
            check(decks.contains(new LevelBay(deck.bay(), deck.level() - 1)), "Upper deck lacks a floor");
        for (LevelBay terrace : terraces) {
            check(decks.contains(terrace), "A raised terrace is unsupported");
            check(!decks.contains(new LevelBay(terrace.bay(), 2)), "Terrace inside enclosed upper floor");
        }
        for (var wall : upperWalls) {
            int side = (int)Math.round(wall.heading() / (Math.PI / 2));
            var bay = new Bay(Math.floor((wall.x() - DX[side] * .25) / 3) * 3 + 1.5,
                Math.floor((wall.y() - DY[side] * .25) / 3) * 3 + 1.5);
            int level = (int)Math.round(wall.heightOffset() / 3);
            check(decks.contains(new LevelBay(bay, level)) && decks.contains(new LevelBay(bay, level + 1)),
                "An upper wall has no matching floor or roof: " + wall);
        }
        int twoStoreyLots = 0, threeStoreyLots = 0;
        for (var plot : world.city.plots()) {
            int x0 = plot.x() * CityLayout.CELL, y0 = plot.y() * CityLayout.CELL;
            int x1 = plot.right() * CityLayout.CELL, y1 = plot.bottom() * CityLayout.CELL;
            int[] floors = new int[4];
            for (double x = x0 + 1.5; x < x1; x += 3)
                for (double y = y0 + 1.5; y < y1; y += 3)
                    for (int level = 1; level <= 3; level++)
                        if (decks.contains(new LevelBay(new Bay(x, y), level))) floors[level]++;
            int actualStoreys = floors[3] > 0 ? 3 : floors[2] > 0 ? 2 : floors[1] > 0 ? 1 : 0;
            check(actualStoreys == world.cityTraversal.rooms(plot).size(), "Incorrect story count for " + plot);
            if (actualStoreys >= 2) twoStoreyLots++;
            if (actualStoreys == 3) threeStoreyLots++;
            int variant = plot.template().variant();
            var category = plot.template().category();
            boolean open = category == CityLayout.Category.OPEN;
            boolean partial = (category == CityLayout.Category.RESOURCE && (variant == 0 || variant == 6)) ||
                (category == CityLayout.Category.HAZARD && (variant == 3 || variant == 6));
            int bayCount = (x1 - x0) * (y1 - y0) / 9;
            check(open ? floors[1] == 0 : partial ? floors[1] > 0 && floors[1] < bayCount :
                floors[1] == bayCount, "Roof footprint does not fit the lot use: " + plot);
            for (int x = plot.x(); x < plot.right(); x++)
                for (int y = plot.y(); y < plot.bottom(); y++)
                    check(macroGround.getOrDefault(key(x, y), 0) == CityLayout.CELL * CityLayout.CELL,
                        "Incorrect source ground coverage at " + x + "," + y);
            for (int x = plot.x() * CityLayout.CELL; x < plot.right() * CityLayout.CELL; x++)
                for (int y = plot.y() * CityLayout.CELL; y < plot.bottom() * CityLayout.CELL; y++) {
                    if (world.city.tile(x, y) == 0) continue;
                    for (int side = 0; side < 4; side++)
                        if (world.city.tile(x + DX[side], y + DY[side]) == 0)
                            check(exteriorAndInterior.contains(new Face(x, y, side)),
                                "A solid-to-walkable boundary lacks wall geometry at " + x + "," + y);
                }
            if (!frontage) continue;
            for (var door : world.city.entrances(plot)) {
                var side = door.side().ordinal();
                if (door.width() == 1
                    && Math.floor(door.x() - DX[side] * .5) > 0
                    && Math.floor(door.y() - DY[side] * .5) > 0
                    && Math.floor(door.x() - DX[side] * .5) < World.SIZE - 1
                    && Math.floor(door.y() - DY[side] * .5) < World.SIZE - 1)
                    check(glazingFreeEntrances.contains(new Bay(door.x(), door.y())),
                        "A frontage doorway lacks its matching lintel at " + door);
            }
        }
        for (String family : Set.of("a", "b")) {
            var mesh = CityStructures.mesh("city-wall-" + family + "-door");
            check(mesh.surfaces().stream().allMatch(face -> face.texture() != null), "Panel lost source UV material");
            check(!coversPoint(mesh, 0, .3) && coversPoint(mesh, 0, .9)
                && coversPoint(mesh, -.3, .3) && coversPoint(mesh, .3, .3),
                "Reimported source panel lost the 1 m by 2.1 m clear doorway");
            var window = CityStructures.mesh("city-upper-" + family + "-window");
            check(!coversPoint(window, 0, .5) && coversPoint(window, -.39, .5) &&
                coversPoint(window, 0, .9), "Upper window needs an unobstructed aperture and solid margins");
            var roof = CityStructures.mesh("city-roof-" + family);
            check(roof.triangleCount() == 12 && roof.surfaces().stream().noneMatch(face ->
                face.texture() == null || face.texture().equals("bars.png")), "Roof deck is a grate");
        }
        check(roads > 200 && exteriorAndInterior.size() > 100 && !decks.isEmpty() &&
            twoStoreyLots > 10 && threeStoreyLots > 0 && !terraces.isEmpty(),
            "Generated city lacks roads, walls, or enough supported upper storeys");
        check(!frontage || lintels > 0, "Frontage generation omitted usable doors");
        check(colliders >= 4 && colliders <= world.urbanProps.size() / 10, "Unexpected obstacle density");
        check(scene.nearby(1.5, 1.5, 19).size() < world.urbanProps.size() / 2, "Renderer scans the whole city");
        check(world.canWalk(world.spawns[0][0], world.spawns[0][1]), "Player spawn blocked");
        System.out.printf("PASS KenneyCityAssemblyTest %s: %d ground wall faces, %d roof bays, "
            + "%d multistorey lots (%d three-storey), %d open terraces, %d frontage lintels%n",
            world.city.version(), exteriorAndInterior.size(), decks.size(), twoStoreyLots, threeStoreyLots,
            terraces.size(), lintels);
    }

    private static double sectionTop(UrbanScene scene, World.UrbanProp prop) {
        return prop.heightOffset() + scene.models().get(prop.model()).bounds()[4] * prop.scale();
    }

    private static void verifyStreetWear(World legacy, World world, UrbanScene scene) {
        var wear = scene.streetWear();
        check(CityStreetWear.generate(legacy).sourceProps().isEmpty()
            && CityStreetWear.generate(legacy).candidates().isEmpty(), "Legacy visual layout changed");
        check(wear.equals(CityStreetWear.generate(world)), "Street wear differs on regeneration");
        check(!wear.sourceProps().isEmpty() && !wear.candidates().isEmpty(), "Street wear is missing");
        var selected = new HashSet<String>();
        var stageOnlyIds = new HashSet<String>();
        for (var prop : wear.sourceProps()) {
            check(scene.instances().contains(prop.instance()), "A live piece did not enter the renderer");
            check(scene.models().containsKey(prop.model()), "A live piece has no verified source model");
            check(world.canWalk(prop.x(), prop.y()), "Live wear introduced a blocking footprint");
            check(world.urbanProps.stream().noneMatch(solid -> solid.x() == prop.x()
                && solid.y() == prop.y()), "Live wear was already present as a host prop");
        }
        for (var prop : wear.candidates()) {
            stageOnlyIds.add(prop.model());
            check(world.canWalk(prop.x(), prop.y()), "Stage preview overlaps an occupied tile");
            selected.add(prop.zone().name());
        }
        check(stageOnlyIds.size() == 9 && selected.size() == 5, "Stage proof omitted a wear family or setting");
        check(scene.instances().stream().noneMatch(prop -> stageOnlyIds.contains(prop.model())),
            "Unreviewed wear entered the live renderer");
        long extraCargoBoxes = world.urbanProps.stream().filter(prop -> prop.solid() &&
            (prop.model().equals("truck-grey-cargo") || prop.model().equals("truck-green-cargo"))).count();
        check(scene.instances().size() == world.urbanProps.size() + world.roomFurnishings().size() + extraCargoBoxes + wear.sourceProps().size() + scene.instances().stream().filter(i -> i.model().equals(UrbanLighting.ROOM_FIXTURE)).count(),
            "Scene does not match the host props, mounted cargo and street wear");
        for (var plot : world.city.plots()) for (var entrance : world.city.entrances(plot)) {
            for (var prop : wear.sourceProps())
                check(Math.hypot(entrance.x() - prop.x(), entrance.y() - prop.y()) >= .5 + prop.radius(),
                    "A live prop intruded on a frontage entrance");
            for (var prop : wear.candidates())
                check(Math.hypot(entrance.x() - prop.x(), entrance.y() - prop.y()) >= .5 + prop.radius(),
                    "A candidate prop intruded on a frontage entrance");
        }
        System.out.printf("PASS Street wear: %d live CC0 debris placements and %d staged candidates%n",
            wear.sourceProps().size(), wear.candidates().size());
    }

    private static boolean coversPoint(GlbMesh mesh, double x, double y) {
        for (var triangle : mesh.triangles()) {
            double a = cross(triangle.ax(), triangle.ay(), triangle.bx(), triangle.by(), x, y);
            double b = cross(triangle.bx(), triangle.by(), triangle.cx(), triangle.cy(), x, y);
            double c = cross(triangle.cx(), triangle.cy(), triangle.ax(), triangle.ay(), x, y);
            if (a >= -1e-7 && b >= -1e-7 && c >= -1e-7 || a <= 1e-7 && b <= 1e-7 && c <= 1e-7)
                return true;
        }
        return false;
    }

    private static double cross(float ax, float ay, float bx, float by, double x, double y) {
        return (bx - ax) * (y - ay) - (by - ay) * (x - ax);
    }

    private static void screenshot(Path path, UrbanScene scene) throws IOException {
        var image = new BufferedImage(480, 300, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        graphics.setColor(new Color(20, 23, 30));
        graphics.fillRect(0, 0, 480, 300);
        double[] depths = new double[480];
        Arrays.fill(depths, 40);
        int rendered = new PropRenderer().draw(graphics, scene, 1.5, 1.5, .25, depths, 480, 300);
        graphics.dispose();
        check(rendered > 5 && ImageIO.write(image, "png", path.toFile()), "City renderer had no scene");
    }

    private static void writeRuntime(Path path, World world, UrbanScene scene) throws IOException {
        try (var out = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
            out.write("{\"placements\":[");
            boolean first = true;
            for (var prop : scene.instances()) {
                first = comma(out, first);
                out.write("{\"model\":\"" + prop.model() + "\",\"x\":" + prop.x()
                    + ",\"y\":" + prop.y() + ",\"heading\":" + prop.heading() + ",\"scale\":"
                    + prop.scale() + ",\"heightOffset\":" + prop.heightOffset() + "}");
            }
            out.write("],\"streetWearCandidates\":[");
            first = true;
            for (var prop : scene.streetWear().candidates()) {
                first = comma(out, first);
                out.write("{\"model\":\"" + prop.model() + "\",\"x\":" + prop.x()
                    + ",\"y\":" + prop.y() + ",\"heading\":" + prop.heading() + ",\"scale\":"
                    + prop.scale() + ",\"heightOffset\":0,\"zone\":\"" + prop.zone() + "\"}");
            }
            out.write("],\"plots\":[");
            first = true;
            for (var plot : world.city.plots()) {
                first = comma(out, first);
                out.write("{\"x\":" + plot.x() * CityLayout.CELL + ",\"y\":" + plot.y() * CityLayout.CELL
                    + ",\"width\":" + (plot.right() - plot.x()) * CityLayout.CELL + ",\"height\":"
                    + (plot.bottom() - plot.y()) * CityLayout.CELL + ",\"category\":\""
                    + plot.template().category().name() + "\"}");
            }
            out.write("],\"derivedMeshes\":{");
            first = true;
            for (Map.Entry<String, GlbMesh> entry : scene.models().entrySet()) {
                if (!CityStructures.isPanel(entry.getKey()) && !CityStructures.isDeck(entry.getKey()) &&
                    !CityStructures.isUpperWindow(entry.getKey())) continue;
                first = comma(out, first);
                out.write("\"" + entry.getKey() + "\":[");
                boolean firstFace = true;
                for (var face : entry.getValue().surfaces()) {
                    firstFace = comma(out, firstFace);
                    var t = face.triangle();
                    out.write("{\"texture\":\"" + face.texture() + "\",\"vertices\":["
                        + vertex(t.ax(), t.ay(), t.az(), face.au(), face.av()) + ","
                        + vertex(t.bx(), t.by(), t.bz(), face.bu(), face.bv()) + ","
                        + vertex(t.cx(), t.cy(), t.cz(), face.cu(), face.cv()) + "]}");
                }
                out.write("]");
            }
            out.write("}}\n");
        }
    }

    private static boolean comma(BufferedWriter out, boolean first) throws IOException {
        if (!first) out.write(",");
        return false;
    }

    private static String vertex(float x, float y, float z, float u, float v) {
        return "[" + x + "," + y + "," + z + "," + u + "," + v + "]";
    }
}
