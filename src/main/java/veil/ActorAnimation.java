package veil;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Bounded pose library for human geometry authored in Y-up, -Z-forward metres. */
public final class ActorAnimation {
    /** Stable model ID and model-local mesh shared by the two renderers. */
    public record Pose(String modelId, GlbMesh mesh) {}

    private static final int MAX_PARTS = 64;
    private static final int MAX_TRIANGLES = 4096;
    private static final float MIN_HEIGHT = 1.60f;
    private static final float MAX_HEIGHT = 2.05f;
    private static final float MAX_SIDE = .47f;
    private static final float MAX_DEPTH = .66f;
    private static final float BIND_GROUND_TOLERANCE = .01f;
    private static final float MOVING_GROUND_TOLERANCE = .04f;
    private static final float LOOP_TOLERANCE = .005f;
    private static final float MOTION_TOLERANCE = .002f;

    private final Pose bind;
    private final Map<PlayerMotion.Clip, List<Pose>> frames;

    private ActorAnimation(Pose bind, Map<PlayerMotion.Clip, List<Pose>> frames) {
        this.bind = bind;
        this.frames = Map.copyOf(frames);
    }

    /** Build once per approved source. A failed source leaves the caller's static model available. */
    public static ActorAnimation precompute(String keyPrefix, RigidGlb source) throws IOException {
        Objects.requireNonNull(source, "actor source");
        List<GlbMesh> parts = source.parts();
        int triangles = parts.stream().mapToInt(GlbMesh::triangleCount).sum();
        if (parts.isEmpty() || parts.size() > MAX_PARTS || triangles < 1 || triangles > MAX_TRIANGLES)
            throw new IOException("Actor pose exceeds its rigid part or triangle budget");

        return precompute(keyPrefix, (clip, phase) ->
            GlbMesh.combineRigid(parts, source.transforms(clip, phase)));
    }

    /** Build the same immutable pose library from the existing actor's weighted rig. */
    public static ActorAnimation precompute(String keyPrefix, SkinGlb source) throws IOException {
        Objects.requireNonNull(source, "actor source");
        return precompute(keyPrefix, source::pose);
    }

    @FunctionalInterface
    private interface PoseSampler {
        GlbMesh evaluate(String clip, double phase) throws IOException;
    }

    private static ActorAnimation precompute(String keyPrefix, PoseSampler sampler) throws IOException {
        if (keyPrefix == null || !keyPrefix.matches("[a-z0-9][a-z0-9-]{0,63}"))
            throw new IllegalArgumentException("Invalid actor animation model prefix");
        GlbMesh bindMesh = sampler.evaluate("", 0);
        if (bindMesh.triangleCount() < 1 || bindMesh.triangleCount() > MAX_TRIANGLES)
            throw new IOException("Actor pose exceeds its triangle budget");
        checkEnvelope(bindMesh, BIND_GROUND_TOLERANCE, "bind");
        var library = new EnumMap<PlayerMotion.Clip, List<Pose>>(PlayerMotion.Clip.class);
        for (PlayerMotion.Clip motion : PlayerMotion.Clip.values()) {
            String clip = motion.name().toLowerCase(Locale.ROOT);
            int samples = switch (motion) { case IDLE -> 8; case WALK -> 12; };
            var poses = new ArrayList<Pose>(samples);
            boolean moving = false;
            for (int frame = 0; frame < samples; frame++) {
                String id = keyPrefix + "-" + clip + "-" + frame;
                GlbMesh mesh = sampler.evaluate(clip, frame / (double) samples);
                checkEnvelope(mesh, MOVING_GROUND_TOLERANCE, id);
                if (frame > 0 && !sameGeometry(poses.get(0).mesh(), mesh, MOTION_TOLERANCE)) moving = true;
                poses.add(new Pose(id, mesh));
            }
            // Reject clips that produce only a static pose.
            if (!moving) throw new IOException("Actor clip has no sampled motion: " + clip);
            GlbMesh end = sampler.evaluate(clip, 1);
            checkEnvelope(end, MOVING_GROUND_TOLERANCE, clip + " end");
            if (!sameGeometry(poses.get(0).mesh(), end, LOOP_TOLERANCE))
                throw new IOException("Actor clip does not close its loop: " + clip);
            library.put(motion, List.copyOf(poses));
        }
        return new ActorAnimation(new Pose(keyPrefix + "-bind", bindMesh), library);
    }

    public Pose bindPose() { return bind; }

    public List<Pose> frames(PlayerMotion.Clip clip) { return frames.get(Objects.requireNonNull(clip)); }

    /** Legacy actors without a host phase retain the validated native bind pose. */
    public Pose pose(PlayerMotion motion) {
        if (motion == null) return bind;
        var samples = frames(motion.clip());
        return samples.get((int) (motion.phase() * samples.size()));
    }

    private static void checkEnvelope(GlbMesh mesh, float groundTolerance, String pose)
            throws IOException {
        float[] b = mesh.bounds();
        for (float coordinate : b)
            if (!Float.isFinite(coordinate)) throw new IOException("Nonfinite actor pose: " + pose);
        if (Math.abs(b[1]) > groundTolerance || b[4] < MIN_HEIGHT || b[4] > MAX_HEIGHT
                || b[0] < -MAX_SIDE || b[3] > MAX_SIDE || b[2] < -MAX_DEPTH || b[5] > MAX_DEPTH)
            throw new IOException("Actor pose exceeds its ground or body envelope: " + pose
                + " " + Arrays.toString(b));
    }

    private static boolean sameGeometry(GlbMesh first, GlbMesh second, float tolerance) {
        if (first.triangleCount() != second.triangleCount()) return false;
        for (int i = 0; i < first.triangleCount(); i++) {
            var a = first.triangles().get(i);
            var b = second.triangles().get(i);
            if (Math.abs(a.ax() - b.ax()) > tolerance || Math.abs(a.ay() - b.ay()) > tolerance
                    || Math.abs(a.az() - b.az()) > tolerance || Math.abs(a.bx() - b.bx()) > tolerance
                    || Math.abs(a.by() - b.by()) > tolerance || Math.abs(a.bz() - b.bz()) > tolerance
                    || Math.abs(a.cx() - b.cx()) > tolerance || Math.abs(a.cy() - b.cy()) > tolerance
                    || Math.abs(a.cz() - b.cz()) > tolerance) return false;
        }
        return true;
    }
}
