package veil;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/** A handoff for one reviewed, already generated City A shop or warehouse plot. */
public record HostCitySceneManifest(UUID worldId, long seed, CityLayout.Version layout,
                                    PlotKey plot, String editorRevision, String recipeRevision) {
    private static final String FORMAT = "malefic-city-a-plot-v1";
    private static final int MAX_BYTES = 512;
    private static final int MAX_PARTS = 512;
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern TEMPLATE = Pattern.compile("[a-z0-9_-]{1,64}");

    public record PlotKey(int x, int z, String template) {
        public PlotKey {
            if (x < 0 || x >= CityLayout.GRID || z < 0 || z >= CityLayout.GRID
                    || template == null || !TEMPLATE.matcher(template).matches())
                throw new IllegalArgumentException("Invalid City A plot key");
        }
    }

    /** Exact structures and traversal derived by the host's existing city generator. */
    public record Resolved(CityLayout.Plot plot, List<CityLayout.Entrance> entrances,
                           List<CityTraversal.Room> rooms, CityTraversal.Stair stair,
                           List<World.UrbanProp> parts, String recipeRevision) {
        public Resolved {
            entrances = List.copyOf(entrances);
            rooms = List.copyOf(rooms);
            parts = List.copyOf(parts);
        }
    }

    public HostCitySceneManifest {
        Objects.requireNonNull(worldId, "world identity");
        Objects.requireNonNull(layout, "city layout");
        Objects.requireNonNull(plot, "city plot");
        if (!isRevision(editorRevision) || !isRevision(recipeRevision))
            throw new IllegalArgumentException("Expected lowercase SHA-256 revisions");
    }

    /** The caller supplies the separately reviewed editor SHA, even for an unchanged seeded plot. */
    public static HostCitySceneManifest prepare(WorldCreationConfig selected, World generated,
            PlotKey plot, String reviewedEditorRevision) throws IOException {
        checkGeneratedWorld(selected, generated);
        if (plot == null || !isRevision(reviewedEditorRevision))
            throw new IOException("A plot and reviewed editor revision are required");
        Resolved recipe = resolve(generated, plot);
        return new HostCitySceneManifest(selected.worldId(), selected.seed(), selected.cityLayout(),
            plot, reviewedEditorRevision, recipe.recipeRevision());
    }

    /** This derives a recipe without selecting it or changing the live world. */
    public Resolved validate(WorldCreationConfig selected, World generated,
                             String reviewedEditorRevision) throws IOException {
        checkGeneratedWorld(selected, generated);
        return validate(selected.worldId(), generated, reviewedEditorRevision);
    }

    Resolved validate(UUID selectedWorld, World generated, String reviewedEditorRevision) throws IOException {
        if (!worldId.equals(selectedWorld) || generated == null || seed != generated.seed
                || layout != generated.city.version())
            throw new IOException("Scene manifest belongs to a different saved world");
        if (!editorRevision.equals(reviewedEditorRevision))
            throw new IOException("Scene manifest does not match the reviewed editor revision");
        Resolved recipe = resolve(generated, plot);
        if (!recipeRevision.equals(recipe.recipeRevision()))
            throw new IOException("Host-derived scene recipe revision changed");
        return recipe;
    }

    public byte[] encode() {
        String canonical = FORMAT + "\nworld=" + worldId + "\nseed=" + seed +
            "\nlayout=" + layout.id() + "\nplot-x=" + plot.x() + "\nplot-z=" + plot.z() +
            "\ntemplate=" + plot.template() + "\neditor=" + editorRevision +
            "\nrecipe=" + recipeRevision + "\n";
        return canonical.getBytes(StandardCharsets.US_ASCII);
    }

    /** Selection can pin this complete manifest revision independently of the recipe digest. */
    public String revision() { return digest(encode()); }

    public static HostCitySceneManifest read(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw new IOException("Scene manifest exceeds its size limit");
        String[] fields = new String(bytes, StandardCharsets.US_ASCII).split("\n", -1);
        if (fields.length != 10 || !FORMAT.equals(fields[0]))
            throw new IOException("Unknown or malformed City A scene manifest");
        try {
            HostCitySceneManifest manifest = new HostCitySceneManifest(
                UUID.fromString(value(fields[1], "world")),
                Long.parseLong(value(fields[2], "seed")),
                CityLayout.Version.fromId(Integer.parseInt(value(fields[3], "layout"))),
                new PlotKey(Integer.parseInt(value(fields[4], "plot-x")),
                    Integer.parseInt(value(fields[5], "plot-z")), value(fields[6], "template")),
                value(fields[7], "editor"), value(fields[8], "recipe"));
            if (!Arrays.equals(manifest.encode(), bytes))
                throw new IllegalArgumentException("Noncanonical City A scene manifest");
            return manifest;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid City A scene manifest", invalid);
        }
    }

    private static void checkGeneratedWorld(WorldCreationConfig selected, World generated)
            throws IOException {
        if (selected == null || generated == null || generated.seed != selected.seed()
                || generated.city.version() != selected.cityLayout())
            throw new IOException("Generated city differs from the saved world's seed or layout");
    }

    /** The editor lists the same exact seeded sites that the host review validator accepts. */
    public static List<PlotKey> reviewablePlots(World world) {
        return world.city.plots().stream().filter(HostCitySceneManifest::pilotTemplate)
            .filter(plot -> world.city.entrances(plot).stream().anyMatch(door -> hasOpenStreetDoor(world, door)))
            .filter(plot -> twoStoreyRoute(world, plot))
            .map(plot -> new PlotKey(plot.x(), plot.y(), plot.template().id()))
            .toList();
    }

    private static boolean pilotTemplate(CityLayout.Plot plot) {
        String id = plot.template().id();
        return (plot.template().category() == CityLayout.Category.SAFE && id.endsWith("_barricaded-shop"))
            || (plot.template().category() == CityLayout.Category.RESOURCE
                && (id.endsWith("_supply-depot") || id.endsWith("_freight-terminal")));
    }

    private static boolean twoStoreyRoute(World world, CityLayout.Plot plot) {
        var rooms = world.cityTraversal.rooms(plot);
        var stairs = world.cityTraversal.stairs(plot);
        return rooms.size() == 2 && stairs.size() == 1 && stairs.get(0).lowerLevel() == 0
            && passesStairRoundTrip(world, stairs.get(0));
    }

    private static Resolved resolve(World world, PlotKey key) throws IOException {
        CityLayout.Plot plot = world.city.plots().stream()
            .filter(p -> p.x() == key.x() && p.y() == key.z() && p.template().id().equals(key.template()))
            .findFirst().orElseThrow(() -> new IOException("Exact City A plot was not found"));
        if (!pilotTemplate(plot)) throw new IOException("Plot is outside the City A host pilot");

        var entrances = world.city.entrances(plot);
        if (entrances.stream().noneMatch(entrance -> hasOpenStreetDoor(world, entrance)))
            throw new IOException("Pilot plot requires an open road-facing entrance");
        var rooms = world.cityTraversal.rooms(plot);
        var stairs = world.cityTraversal.stairs(plot);
        if (!twoStoreyRoute(world, plot))
            throw new IOException("Pilot plot has no supported upper-storey round trip");

        var parts = new ArrayList<World.UrbanProp>();
        CityStructures.place(world.city, plot, world.cityTraversal, parts);
        if (parts.size() > MAX_PARTS || parts.stream().noneMatch(part -> CityStructures.isStair(part.model()))
                || parts.stream().noneMatch(part -> CityStructures.isDeck(part.model())
                    && part.model().contains("-cut-")))
            throw new IOException("Pilot plot is missing a stair or matching deck opening");

        CityTraversal.Stair stair = stairs.get(0);
        return new Resolved(plot, entrances, rooms, stair, parts,
            recipeRevision(world, plot, entrances, rooms, stair, parts));
    }

    private static boolean hasOpenStreetDoor(World world, CityLayout.Entrance entrance) {
        if (!entrance.roadFacing()) return false;
        int dx = switch (entrance.side()) { case EAST -> 1; case WEST -> -1; default -> 0; };
        int dz = switch (entrance.side()) { case SOUTH -> 1; case NORTH -> -1; default -> 0; };
        for (double along = -.5; along <= .5; along += .125)
            if (!world.canWalk(entrance.x() + dx * along, entrance.y() + dz * along)) return false;
        return true;
    }

    private static boolean passesStairRoundTrip(World world, CityTraversal.Stair stair) {
        double ground = -.35, upper = stair.run() + .35;
        var start = new CityTraversal.Pose(stair.worldX(ground, 0), stair.worldY(ground, 0), 0, 0, -1);
        CityTraversal.Pose top = walkStair(world, stair, start, ground, upper, 1);
        return top != null && walkStair(world, stair, top, upper, ground, 0) != null;
    }

    private static CityTraversal.Pose walkStair(World world, CityTraversal.Stair stair,
            CityTraversal.Pose start, double from, double to, int targetLevel) {
        int steps = (int) Math.ceil(Math.abs(to - from) / .08);
        CityTraversal.Pose pose = start;
        for (int i = 1; i <= steps; i++) {
            double along = from + (to - from) * i / steps;
            double x = stair.worldX(along, 0), z = stair.worldY(along, 0);
            pose = world.cityTraversal.step(pose, x, z);
            // Ground and the low stair approach still require the normal ground footprint.
            if (pose == null || (pose.level() == 0 && (pose.stair() < 0 || pose.elevation() < .5)
                    && !world.canWalk(x, z))) return null;
        }
        return pose.level() == targetLevel && pose.stair() < 0 ? pose : null;
    }

    private static String recipeRevision(World world, CityLayout.Plot plot,
            List<CityLayout.Entrance> entrances, List<CityTraversal.Room> rooms,
            CityTraversal.Stair stair, List<World.UrbanProp> parts) {
        var recipe = new StringBuilder("city-a-seeded-plot-recipe-v1\n");
        row(recipe, "plot", world.seed, world.city.version().id(), plot.x(), plot.y(), plot.template().id());
        row(recipe, "dimensions", CityTraversal.BAY, CityTraversal.DECK_THICKNESS,
            CityTraversal.BODY_RADIUS, CityTraversal.STAIR_WIDTH, CityTraversal.HEADROOM_START);
        int left = plot.x() * CityLayout.CELL, right = plot.right() * CityLayout.CELL;
        int front = plot.y() * CityLayout.CELL, back = plot.bottom() * CityLayout.CELL;
        for (int z = Math.max(0, front - 1); z <= Math.min(World.SIZE - 1, back); z++) {
            var tiles = new StringBuilder();
            for (int x = Math.max(0, left - 1); x <= Math.min(World.SIZE - 1, right); x++)
                tiles.append(world.tile(x, z)).append(',');
            row(recipe, "tiles", z, tiles);
        }
        for (World.UrbanProp prop : world.urbanProps) {
            double reach = prop.radius() + CityTraversal.BODY_RADIUS + 1;
            if (prop.solid() && prop.x() + reach >= left && prop.x() - reach <= right
                    && prop.y() + reach >= front && prop.y() - reach <= back)
                propRow(recipe, "obstacle", prop);
        }
        for (CityLayout.Entrance entrance : entrances)
            row(recipe, "door", entrance.side(), entrance.x(), entrance.y(), entrance.width(), entrance.roadFacing());
        for (CityTraversal.Room room : rooms)
            row(recipe, "room", room.level(), room.minX(), room.minY(), room.maxX(), room.maxY(),
                room.elevation(), room.ceiling());
        row(recipe, "stair", stair.id(), stair.lowerLevel(), stair.x(), stair.y(), stair.side(),
            stair.run(), stair.heading(), stair.lowerElevation());
        for (World.UrbanProp prop : parts) propRow(recipe, "part", prop);
        return digest(recipe.toString().getBytes(StandardCharsets.US_ASCII));
    }

    private static void propRow(StringBuilder recipe, String type, World.UrbanProp prop) {
        row(recipe, type, prop.model(), prop.x(), prop.y(), prop.heading(), prop.scale(),
            prop.radius(), prop.heightOffset());
    }

    private static void row(StringBuilder recipe, String type, Object... fields) {
        recipe.append(type);
        for (Object field : fields) recipe.append('|').append(
            field instanceof Double number ? Double.toHexString(number) : field);
        recipe.append('\n');
    }

    private static String value(String field, String key) {
        if (!field.startsWith(key + "=")) throw new IllegalArgumentException("Expected field " + key);
        return field.substring(key.length() + 1);
    }

    private static boolean isRevision(String hash) {
        return hash != null && SHA256.matcher(hash).matches();
    }

    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK SHA-256 unavailable", impossible);
        }
    }
}
