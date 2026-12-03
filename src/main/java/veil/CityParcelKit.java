package veil;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;
import javax.imageio.ImageIO;

/** Exact, source-backed shells for the two named City A parcels. */
final class CityParcelKit {
    private static final long SEED = 20261020L;
    private static final String SHOP = "-fitted-shop";
    private static final String SHOP_FRONT = "-fitted-shop-front";
    private static final String WAREHOUSE = "-fitted-warehouse";

    private record Shell(List<World.UrbanProp> stock, List<World.UrbanProp> fit) {}
    private record Installation(int index, Shell shell) {}

    private CityParcelKit() {}

    /** Validate both exact generated shells before replacing either one. */
    static void applyTo(World world) {
        var sites = new ArrayList<Installation>();
        for (var key : keys()) {
            Shell shell = shell(world, key);
            sites.add(new Installation(exactIndex(world.urbanProps, shell.stock()), shell));
        }
        sites.sort(Comparator.comparingInt(Installation::index).reversed());
        for (var site : sites) {
            world.urbanProps.subList(site.index(), site.index() + site.shell().stock().size()).clear();
            world.urbanProps.addAll(site.index(), site.shell().fit());
        }
    }

    /** Exact placements, including the retained stair, doors and cut floor bays. */
    static List<World.UrbanProp> fittedParts(World world, HostCitySceneManifest.PlotKey key) {
        return shell(world, key).fit();
    }

    private static List<HostCitySceneManifest.PlotKey> keys() {
        return List.of(CityParcelFit.SHOP, CityParcelFit.WAREHOUSE);
    }

    private static Shell shell(World world, HostCitySceneManifest.PlotKey key) {
        if (world.seed != SEED || world.city.version() != CityLayout.Version.FRONTAGE || !keys().contains(key))
            throw new IllegalArgumentException("City A fitted kit requires the two reference Frontage parcels");
        var plot = world.city.plots().stream().filter(lot -> lot.x() == key.x() && lot.y() == key.z()
            && lot.template().id().equals(key.template())).findFirst().orElseThrow(() ->
                new IllegalArgumentException("The exact City A fitted parcel is missing"));
        var stock = new ArrayList<World.UrbanProp>();
        CityStructures.place(world.city, plot, world.cityTraversal, stock);
        boolean shop = CityParcelFit.SHOP.equals(key);
        var fit = new ArrayList<World.UrbanProp>();
        for (var part : stock) {
            String model = part.model();
            if (part.solid()) throw new IllegalArgumentException("Fitted City A shells cannot alter a collider");
            // Keep original door assemblies, canopy structure and all their asset-level openings.
            if (model.contains("-door") || model.startsWith("wall-")) {
                fit.add(part);
                continue;
            }
            if (!CityStructures.isPanel(model) && !CityStructures.isUpperWindow(model)
                    && !CityStructures.isDeck(model) && !CityStructures.isStair(model))
                throw new IllegalArgumentException("Unknown source part in the fitted City A shell");
            boolean storefront = shop && part.y() == 120 && part.heading() == Math.PI
                && part.heightOffset() == 0;
            String finish = storefront ? SHOP_FRONT : shop ? SHOP : WAREHOUSE;
            fit.add(new World.UrbanProp(model + finish, part.x(), part.y(), part.heading(), part.scale(),
                part.radius(), part.heightOffset()));
        }
        fit.add(joinedCanopy(world, plot, stock, shop));
        return new Shell(List.copyOf(stock), List.copyOf(fit));
    }

    /** Extend the original native canopy by one supported, unoccupied setback bay. */
    private static World.UrbanProp joinedCanopy(World world, CityLayout.Plot plot,
            List<World.UrbanProp> stock, boolean shop) {
        String model = shop ? "wall-a-open" : "wall-b-open";
        String roof = shop ? "city-roof-a" : "city-roof-b";
        double x = shop ? 40.5 : 109.5;
        double z = shop ? 109.5 : 28.5;
        double yaw = shop ? Math.PI : Math.PI / 2;
        int bay = CityStructures.BAY;
        double half = bay / 2.0;
        var neighbor = new World.UrbanProp(model, x + (shop ? bay : 0), z + (shop ? 0 : bay), yaw, bay, 0, bay);
        var slab = new World.UrbanProp(roof, x, z, 0, bay, 0, bay - CityTraversal.DECK_THICKNESS);
        var rooms = world.cityTraversal.rooms(plot);
        if (rooms.size() != 2 || Collections.frequency(stock, neighbor) != 1
                || Collections.frequency(stock, slab) != 1
                || stock.stream().anyMatch(p -> p.x() == x && p.y() == z && p.heightOffset() >= bay)
                || !rooms.get(0).contains(x, z, half - .001)
                || world.cityTraversal.roomAt(1, x, z) != null)
            throw new IllegalArgumentException("The fitted terrace requires its original canopy and vacant roof bay");
        return new World.UrbanProp(model, x, z, yaw, bay, 0, bay);
    }

    private static int exactIndex(List<World.UrbanProp> installed, List<World.UrbanProp> shell) {
        int index = Collections.indexOfSubList(installed, shell);
        if (index < 0 || index != Collections.lastIndexOfSubList(installed, shell))
            throw new IllegalArgumentException("The exact City A shell is missing, modified or duplicated");
        return index;
    }

    static String seededModel(String model) {
        for (String suffix : new String[]{SHOP_FRONT, SHOP, WAREHOUSE})
            if (model.endsWith(suffix)) return model.substring(0, model.length() - suffix.length());
        return model;
    }

    /** Use the same native coordinates, UV seams and surface coverage in both renderers. */
    static GlbMesh finish(String model, GlbMesh stock) throws IOException {
        String seeded = seededModel(model);
        boolean shop = !model.endsWith(WAREHOUSE);
        boolean storefront = model.endsWith(SHOP_FRONT);
        boolean walks = seeded.contains("-floor") || CityStructures.isStair(seeded);
        String walkTexture = shop ? "planks.png" : "tiles.png";
        int palette = shop ? 0xffeee0 : 0xe0edda;
        var surfaces = new ArrayList<GlbMesh.Surface>();
        BufferedImage alternate = null;
        for (var face : stock.surfaces()) {
            String texture = face.texture();
            var triangle = face.triangle();
            String alternateTexture = texture;
            if (walks && upward(triangle)) alternateTexture = walkTexture;
            else if (storefront && "wall_lines.png".equals(texture)) alternateTexture = "wall.png";
            int color = triangle.rgb();
            if (!java.util.Objects.equals(texture, alternateTexture)) {
                // Each model changes at most one texture. Keep the software fallback close to the UV sample.
                if (alternate == null) {
                    alternate = ImageIO.read(new ByteArrayInputStream(KenneyAssetPack.load().texture(alternateTexture)));
                    if (alternate == null) throw new IOException("Invalid City A finish: " + alternateTexture);
                }
                color = sample(alternate, (face.au() + face.bu() + face.cu()) / 3,
                    (face.av() + face.bv() + face.cv()) / 3);
            }
            var painted = new GlbMesh.Triangle(triangle.ax(), triangle.ay(), triangle.az(),
                triangle.bx(), triangle.by(), triangle.bz(), triangle.cx(), triangle.cy(), triangle.cz(),
                multiply(color, palette));
            surfaces.add(new GlbMesh.Surface(painted, alternateTexture, face.au(), face.av(), face.bu(), face.bv(),
                face.cu(), face.cv(), multiply(face.tintRgb(), palette), face.alphaMode(), face.opacity(), face.alphaCutoff()));
        }
        return GlbMesh.authoredSurfaces(surfaces);
    }

    private static boolean upward(GlbMesh.Triangle triangle) {
        return triangle.az() == triangle.bz() && triangle.az() == triangle.cz()
            ? false : triangle.ay() == triangle.by() && triangle.ay() == triangle.cy()
                && (triangle.bz() - triangle.az()) * (triangle.cx() - triangle.ax())
                    > (triangle.bx() - triangle.ax()) * (triangle.cz() - triangle.az());
    }

    private static int sample(BufferedImage image, float u, float v) {
        int x = (int)((u - Math.floor(u)) * image.getWidth());
        int y = (int)((v - Math.floor(v)) * image.getHeight());
        return image.getRGB(x, y) & 0xffffff;
    }

    private static int multiply(int rgb, int palette) {
        int r = (rgb >> 16 & 255) * (palette >> 16 & 255) / 255;
        int g = (rgb >> 8 & 255) * (palette >> 8 & 255) / 255;
        int b = (rgb & 255) * (palette & 255) / 255;
        return r << 16 | g << 8 | b;
    }

    /** Bind the applied recipe to both exact seeded topologies, installed meshes and atlas bytes. */
    static String recipeRevision(World applied) {
        var recipe = new StringBuilder("malefic-city-a-fitted-kit-v1\n");
        var models = new TreeSet<String>();
        var textures = new TreeSet<String>();
        try {
            for (var key : keys()) {
                var parts = fittedParts(applied, key);
                exactIndex(applied.urbanProps, parts);
                recipe.append(HostCitySceneManifest.resolve(applied, key).recipeRevision()).append('\n');
                for (var part : parts) {
                    models.add(part.model());
                    recipe.append(part.model());
                    for (double d : new double[]{part.x(), part.y(), part.heading(), part.scale(),
                            part.radius(), part.heightOffset()})
                        recipe.append('|').append(Double.toHexString(d));
                    recipe.append('\n');
                }
            }
            for (String model : models) {
                recipe.append(model).append('\n');
                var mesh = model.startsWith("wall-") ? GlbMesh.asset(model) : CityStructures.mesh(model);
                for (var face : mesh.surfaces()) appendFace(recipe, face, textures);
            }
            for (String texture : textures) recipe.append(texture).append('|')
                .append(HostCitySceneManifest.digest(KenneyAssetPack.load().texture(texture))).append('\n');
            return HostCitySceneManifest.digest(recipe.toString().getBytes(StandardCharsets.US_ASCII));
        } catch (IOException invalid) {
            throw new IllegalArgumentException("Cannot verify the City A fitted parcel recipe", invalid);
        }
    }

    private static void appendFace(StringBuilder recipe, GlbMesh.Surface face, TreeSet<String> textures) {
        var t = face.triangle();
        if (face.texture() != null) textures.add(face.texture());
        recipe.append(face.texture()).append('|').append(face.alphaMode()).append('|').append(t.rgb())
            .append('|').append(face.tintRgb());
        for (float value : new float[]{t.ax(), t.ay(), t.az(), t.bx(), t.by(), t.bz(), t.cx(), t.cy(),
                t.cz(), face.au(), face.av(), face.bu(), face.bv(), face.cu(), face.cv(), face.opacity(), face.alphaCutoff()})
            recipe.append('|').append(Float.toHexString(value));
        recipe.append('\n');
    }
}
