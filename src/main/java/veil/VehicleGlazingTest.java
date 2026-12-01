package veil;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import javax.imageio.ImageIO;

/** Rays from the driving seat must encounter separate glass beside an opaque frame. */
public final class VehicleGlazingTest {
    private VehicleGlazingTest() {}

    private record Vec(double x, double y, double z) {
        Vec minus(Vec b) { return new Vec(x - b.x, y - b.y, z - b.z); }
        Vec cross(Vec b) { return new Vec(y*b.z - z*b.y, z*b.x - x*b.z, x*b.y - y*b.x); }
        double dot(Vec b) { return x*b.x + y*b.y + z*b.z; }
    }

    private record Hit(GlbMesh.Surface surface, double t) {}
    private static final Vec DRIVER = new Vec(-.18, .715, -.445);

    public static void main(String[] args) throws Exception {
        KenneyAssetPack source = KenneyAssetPack.load();
        for (String id : new String[]{"truck-grey", "truck-green"}) {
            GlbMesh original = GlbMesh.read(source.model(id + ".glb"), source::texture);
            GlbMesh cab = GlbMesh.asset(id);
            check(Arrays.equals(original.bounds(), cab.bounds()), id + " source silhouette moved");
            double originalArea = original.triangles().stream().mapToDouble(VehicleGlazingTest::area).sum();
            double glazedArea = cab.triangles().stream().mapToDouble(VehicleGlazingTest::area).sum();
            check(Math.abs(originalArea - glazedArea) < .00001, id + " frame coverage changed");
            check(cab.surfaces().stream().filter(s -> s.alphaMode() == GlbMesh.AlphaMode.BLEND)
                .allMatch(s -> s.texture() == null && s.opacity() == .23f), id + " old window paint remains");
            for (double x : new double[]{-.25,-.12,0,.12,.25})
                for (double y : new double[]{.60,.67,.74}) {
                    // Aim exactly through this point on the native sloped cab front.
                    double z = -.822 + (y - .535) * (.074 / .245);
                    pane(cab, new Vec(x, y, z), id + " windshield");
                }
            for (double side : new double[]{-.415, .415}) {
                pane(cab, new Vec(side, .696, -.570), id + " front side pane");
                pane(cab, new Vec(side, .696, -.400), id + " quarter pane");
                Hit pillar = closest(cab, DRIVER, new Vec(side, .715, -.445));
                check(pillar != null && pillar.surface.alphaMode() == GlbMesh.AlphaMode.OPAQUE,
                    id + " should retain its central cab pillar");
            }
            check(GlbMesh.asset(id + "-cargo").surfaces().stream()
                .allMatch(s -> s.alphaMode() == GlbMesh.AlphaMode.OPAQUE), id + " cargo was glazed");
        }
        importerModes();
        System.out.println("PASS VehicleGlazingTest: source silhouette, preserved pillars, 38 clear cab rays, and native GLB alpha");
    }

    private static void pane(GlbMesh model, Vec target, String label) {
        Hit originalHit = closest(model, DRIVER, target);
        check(originalHit != null && originalHit.surface.alphaMode() == GlbMesh.AlphaMode.BLEND &&
            Math.abs(originalHit.t - 1.0) < .02, label + " is blocked by an opaque cab face");
    }

    private static Hit closest(GlbMesh model, Vec origin, Vec target) {
        Vec ray = target.minus(origin);
        Hit nearest = null;
        for (GlbMesh.Surface surface : model.surfaces()) {
            GlbMesh.Triangle t = surface.triangle();
            Vec a = new Vec(t.ax(),t.ay(),t.az()), b = new Vec(t.bx(),t.by(),t.bz());
            Vec c = new Vec(t.cx(),t.cy(),t.cz());
            Vec edgeA = b.minus(a), edgeB = c.minus(a);
            Vec p = ray.cross(edgeB);
            double det = edgeA.dot(p);
            if (Math.abs(det) < 1e-12) continue;
            Vec s = origin.minus(a);
            double u = s.dot(p) / det;
            Vec q = s.cross(edgeA);
            double v = ray.dot(q) / det;
            double distance = edgeB.dot(q) / det;
            if (distance < .0001 || u < -1e-6 || v < -1e-6 || u + v > 1.000001) continue;
            if (nearest == null || distance < nearest.t) nearest = new Hit(surface, distance);
        }
        return nearest;
    }

    private static double area(GlbMesh.Triangle t) {
        Vec a = new Vec(t.ax(),t.ay(),t.az()), b = new Vec(t.bx(),t.by(),t.bz());
        Vec c = new Vec(t.cx(),t.cy(),t.cz());
        Vec normal = b.minus(a).cross(c.minus(a));
        return Math.sqrt(normal.dot(normal)) / 2;
    }

    private static void importerModes() throws Exception {
        BufferedImage image = new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, 0x40123456);
        image.setRGB(1, 0, 0xffaabbcc);
        var png = new ByteArrayOutputStream();
        check(ImageIO.write(image, "PNG", png), "PNG writer missing");
        byte[] pixels = png.toByteArray();
        int binSize = (60 + pixels.length + 3) & ~3;
        String json = """
            {"asset":{"version":"2.0"},"buffers":[{"byteLength":%d}],
             "bufferViews":[{"buffer":0,"byteOffset":0,"byteLength":36},
                            {"buffer":0,"byteOffset":36,"byteLength":24},
                            {"buffer":0,"byteOffset":60,"byteLength":%d}],
             "accessors":[{"bufferView":0,"componentType":5126,"count":3,"type":"VEC3"},
                          {"bufferView":1,"componentType":5126,"count":3,"type":"VEC2"}],
             "meshes":[{"primitives":[{"attributes":{"POSITION":0,"TEXCOORD_0":1},"material":0},
                                        {"attributes":{"POSITION":0},"material":1},
                                        {"attributes":{"POSITION":0},"material":2}]}],
             "images":[{"mimeType":"image/png","bufferView":2}],"textures":[{"source":0}],
             "materials":[{"alphaMode":"BLEND","pbrMetallicRoughness":{"baseColorTexture":{"index":0},"baseColorFactor":[1,1,1,0.25]}},
                          {"alphaMode":"MASK","alphaCutoff":0.3,"pbrMetallicRoughness":{"baseColorFactor":[0.8,0.1,0.1,0.6]}},
                          {"pbrMetallicRoughness":{"baseColorFactor":[0.1,0.1,0.1,0.15]}}]}
            """.formatted(binSize, pixels.length);
        byte[] gltf = (json + " ".repeat((4 - json.length() % 4) % 4)).getBytes(StandardCharsets.UTF_8);
        ByteBuffer file = ByteBuffer.allocate(28 + gltf.length + binSize).order(ByteOrder.LITTLE_ENDIAN);
        file.putInt(0x46546c67).putInt(2).putInt(file.capacity());
        file.putInt(gltf.length).putInt(0x4e4f534a).put(gltf);
        file.putInt(binSize).putInt(0x004e4942);
        for (float coord : new float[]{0,0,0, 1,0,0, 0,0,1, 0,0, 1,0, 0,1}) file.putFloat(coord);
        file.put(pixels);
        GlbMesh model = GlbMesh.read(file.array());
        var blend = model.surfaces().get(0);
        check(blend.alphaMode() == GlbMesh.AlphaMode.BLEND && blend.opacity() == .25f &&
            Arrays.equals(model.textureBytes(blend.texture()), pixels), "incomplete embedded transparent texture");
        check((model.textureImage(blend.texture()).getRGB(0,0) >>> 24) == 64, "embedded source alpha stripped");
        var mask = model.surfaces().get(1);
        check(mask.alphaMode() == GlbMesh.AlphaMode.MASK && mask.alphaCutoff() == .3f && mask.opacity() == .6f,
            "MASK lost explicit cutoff or factor");
        var opaque = model.surfaces().get(2);
        check(opaque.alphaMode() == GlbMesh.AlphaMode.OPAQUE && opaque.opacity() == 1f,
            "OPAQUE unexpectedly uses the base color alpha");
    }

    private static void check(boolean condition, String problem) {
        if (!condition) throw new AssertionError(problem);
    }
}
