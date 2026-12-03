package veil;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import javax.imageio.ImageIO;

/** Native-axis sampling and validation through an independent animated, textured GLB fixture. */
public final class ActorAnimationTest {
    private static final String PREFIX = "hero-warden-anim";

    @FunctionalInterface
    private interface Check { void run() throws IOException; }

    private static void require(boolean valid, String detail) {
        if (!valid) throw new AssertionError(detail);
    }

    private static void reject(String expected, Check check) {
        try {
            check.run();
            throw new AssertionError("Accepted invalid actor pose: " + expected);
        } catch (IOException failure) {
            require(failure.getMessage().contains(expected), "Unexpected rejection: " + failure.getMessage());
        }
    }

    private static boolean near(float a, float b) { return Math.abs(a - b) < .0001f; }

    private static RigidGlb fixture(String walk, double y, float middle, float end) throws IOException {
        var atlas = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        atlas.setRGB(0, 0, 0x486c59);
        atlas.setRGB(1, 0, 0x6c5948);
        atlas.setRGB(0, 1, 0x846941);
        atlas.setRGB(1, 1, 0x30402e);
        var png = new ByteArrayOutputStream();
        require(ImageIO.write(atlas, "PNG", png), "test atlas encoding");
        byte[] image = png.toByteArray();
        int binSize = (180 + image.length + 3) & ~3;
        String json = """
            {"asset":{"version":"2.0"},"buffers":[{"byteLength":%d}],
             "bufferViews":[{"buffer":0,"byteOffset":0,"byteLength":36},
                            {"buffer":0,"byteOffset":36,"byteLength":36},
                            {"buffer":0,"byteOffset":72,"byteLength":24},
                            {"buffer":0,"byteOffset":96,"byteLength":12},
                            {"buffer":0,"byteOffset":108,"byteLength":36},
                            {"buffer":0,"byteOffset":144,"byteLength":36},
                            {"buffer":0,"byteOffset":180,"byteLength":%d}],
             "accessors":[{"bufferView":0,"componentType":5126,"count":3,"type":"VEC3"},
                          {"bufferView":1,"componentType":5126,"count":3,"type":"VEC3"},
                          {"bufferView":2,"componentType":5126,"count":3,"type":"VEC2"},
                          {"bufferView":3,"componentType":5126,"count":3,"type":"SCALAR"},
                          {"bufferView":4,"componentType":5126,"count":3,"type":"VEC3"},
                          {"bufferView":5,"componentType":5126,"count":3,"type":"VEC3"}],
             "images":[{"mimeType":"image/png","bufferView":6}],"textures":[{"source":0}],
             "materials":[{"pbrMetallicRoughness":{"baseColorTexture":{"index":0}}}],
             "meshes":[{"primitives":[{"attributes":{"POSITION":0,"TEXCOORD_0":2},"material":0}]},
                       {"primitives":[{"attributes":{"POSITION":1,"TEXCOORD_0":2},"material":0}]}],
             "nodes":[{"translation":[0.05,%s,0],"children":[1,2]},{"mesh":0},{"mesh":1}],
             "scenes":[{"nodes":[0]}],"scene":0,
             "animations":[{"name":"idle","samplers":[{"input":3,"output":4}],
                            "channels":[{"sampler":0,"target":{"node":2,"path":"translation"}}]},
                           {"name":"%s","samplers":[{"input":3,"output":5}],
                            "channels":[{"sampler":0,"target":{"node":2,"path":"translation"}}]}]}
            """.formatted(binSize, image.length, Double.toString(y), walk);
        byte[] gltf = (json + " ".repeat((4 - json.length() % 4) % 4)).getBytes(StandardCharsets.UTF_8);
        ByteBuffer glb = ByteBuffer.allocate(28 + gltf.length + binSize).order(ByteOrder.LITTLE_ENDIAN);
        glb.putInt(0x46546c67).putInt(2).putInt(glb.capacity());
        glb.putInt(gltf.length).putInt(0x4e4f534a).put(gltf);
        glb.putInt(binSize).putInt(0x004e4942);
        for (float value : new float[]{
                -.27f,0,-.20f, .27f,0,.15f, .10f,1.80f,-.31f,
                .27f,1.0f,-.13f, .33f,1.25f,-.51f, .41f,1.0f,.04f,
                0,0, 1,0, 0,1,
                0,.5f,1,
                0,0,0, 0,0,.09f, 0,0,0,
                0,0,0, 0,0,middle, 0,0,end})
            glb.putFloat(value);
        glb.put(image);
        return RigidGlb.read(glb.array());
    }

    private static void verifyPoses() throws IOException {
        var model = ActorAnimation.precompute(PREFIX, fixture("walk", 0, -.12f, 0));
        var bind = model.bindPose();
        require(bind == model.pose(null), "legacy phase did not reuse the bind pose");
        var body = bind.mesh().triangles().get(0);
        require(near(body.ax(), -.22f) && near(body.az(), -.20f) && near(body.cy(), 1.80f),
            "native bind axis or inherited root transform changed");
        var idle = model.pose(new PlayerMotion(PlayerMotion.Clip.IDLE, 128));
        var walk = model.pose(new PlayerMotion(PlayerMotion.Clip.WALK, 128));
        require(idle.modelId().equals(PREFIX + "-idle-4") && walk.modelId().equals(PREFIX + "-walk-6"),
            "host phase did not select the expected cached pose IDs");
        require(walk == model.pose(new PlayerMotion(PlayerMotion.Clip.WALK, 128))
                && model.pose(new PlayerMotion(PlayerMotion.Clip.WALK, 255)) == model.frames(PlayerMotion.Clip.WALK).get(11),
            "pose lookup did not reuse the bounded frames");
        var arm = bind.mesh().triangles().get(1);
        require(near(idle.mesh().triangles().get(1).az(), arm.az() + .09f)
                && near(walk.mesh().triangles().get(1).az(), arm.az() - .12f)
                && walk.mesh().triangles().get(0).equals(body),
            "animation moved the wrong rigid part/axis");
        var face = bind.mesh().surfaces().get(1);
        var movingFace = walk.mesh().surfaces().get(1);
        require(face.texture().equals(movingFace.texture()) && movingFace.bu() == face.bu()
                && movingFace.cv() == face.cv()
                && Arrays.equals(bind.mesh().textureBytes(face.texture()), walk.mesh().textureBytes(face.texture())),
            "sampling lost the original atlas or UVs");
        var atlas = bind.mesh().textureImage(face.texture());
        require(atlas != null && atlas == idle.mesh().textureImage(face.texture())
                && atlas == walk.mesh().textureImage(face.texture()),
            "All sampled poses should share one decoded source atlas");
        var ids = new HashSet<String>();
        ids.add(bind.modelId());
        for (var clip : PlayerMotion.Clip.values())
            for (var frame : model.frames(clip)) require(ids.add(frame.modelId()), "duplicate cached pose ID");
        require(ids.size() == 21, "actor pose budget changed");
        try {
            model.frames(PlayerMotion.Clip.WALK).add(bind);
            throw new AssertionError("pose bank list is mutable");
        } catch (UnsupportedOperationException expected) {
            // Rendering clients can share the list without copying it.
        }
    }

    public static void main(String[] args) throws IOException {
        verifyPoses();
        reject("no sampled motion: walk", () -> ActorAnimation.precompute(PREFIX, fixture("wrong-name", 0, -.12f, 0)));
        reject("no sampled motion: walk", () -> ActorAnimation.precompute(PREFIX, fixture("walk", 0, 0, 0)));
        reject("does not close its loop", () -> ActorAnimation.precompute(PREFIX, fixture("walk", 0, -.12f, .08f)));
        reject("ground or body envelope", () -> ActorAnimation.precompute(PREFIX, fixture("walk", .08, -.12f, 0)));
        reject("ground or body envelope", () -> ActorAnimation.precompute(PREFIX, fixture("walk", 0, -.30f, 0)));
        reject("Nonfinite GLB animation", () -> ActorAnimation.precompute(PREFIX, fixture("walk", 0, Float.NaN, 0)));
        if (args.length == 1) {
            var candidate = ActorAnimation.precompute(PREFIX, RigidGlb.read(Files.readAllBytes(Path.of(args[0]))));
            var bind = candidate.bindPose().mesh();
            var texture = bind.surfaces().stream().map(GlbMesh.Surface::texture)
                .filter(java.util.Objects::nonNull).findFirst().orElseThrow();
            var atlas = bind.textureImage(texture);
            require(atlas != null, "Staged Warden must load its embedded atlas");
            for (var clip : PlayerMotion.Clip.values())
                for (var sample : candidate.frames(clip))
                    require(atlas == sample.mesh().textureImage(texture), "Staged poses decoded separate atlases");
            System.out.printf("PASS authored candidate parts rendered into %d poses, %d triangles per pose, bind %s%n",
                1 + candidate.frames(PlayerMotion.Clip.IDLE).size() + candidate.frames(PlayerMotion.Clip.WALK).size(),
                candidate.bindPose().mesh().triangleCount(), Arrays.toString(candidate.bindPose().mesh().bounds()));
        }
        System.out.println("PASS ActorAnimationTest: native axis, shared 21 poses, host phase, atlas, bounds and loop rejection");
    }
}
