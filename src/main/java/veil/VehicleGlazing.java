package veil;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** Cuts the painted panes out of the original Kenney cab UVs without moving the truck skin. */
final class VehicleGlazing {
    private static final Map<String, String> STOCK_BODIES = Map.of(
        "truck-grey", "873e33b96f5c6509c08df3348164c38a5ed2633c34fd3c461df081d446e48737",
        "truck-green", "a322288e2dbdc56b126751951451cf5d3014f5b04232fa66e84b74d1a941f9f4"
    );
    private static final float GLASS_OPACITY = .23f;
    private static final int GLASS_RGB = 0x91aaaa;
    private static final double EPSILON = 1e-8;

    // Outline points are traced from the centers of the glass/gasket boundary
    // pixels in the shared 128×128 CC0 truck and truck_alien texture layout.
    private static final List<Point> WINDSCREEN = points(
        3.60,90.85, 38.40,90.85, 39.10,91.75, 39.10,102.05,
        38.35,102.65, 3.55,102.65, 2.75,101.95, 2.75,92.05
    );
    private static final List<Point> DOOR_GLASS = points(
        6.40,17.55, 24.60,17.55, 24.95,18.40, 24.20,33.75,
        23.20,35.00, 3.05,40.20, 1.95,39.10, 2.20,34.90, 5.25,20.10
    );
    private static final List<Point> QUARTER_GLASS = points(
        30.20,18.65, 35.85,18.55, 35.85,35.35, 29.85,35.15, 28.95,34.20
    );

    private VehicleGlazing() {}

    static GlbMesh prepare(GlbMesh body, String modelId, byte[] source) {
        String stock = STOCK_BODIES.get(modelId);
        if (stock == null || !stock.equals(sha256(source))) return body;

        var result = new ArrayList<GlbMesh.Surface>(body.surfaces().size() * 2);
        int painted = 0;
        int glazed = 0;
        for (GlbMesh.Surface surface : body.surfaces()) {
            if (matchesTexture(surface.texture())) {
                List<Vertex> triangle = vertices(surface);
                // The tiled side-wall UVs run from -3..-2 in U and -1..0 in V.
                // The sloped windscreen's separate atlas island wraps U by 1.
                if (sideWall(triangle)) {
                    glazed += emitPane(result, surface, triangle, 3, 1, List.of(DOOR_GLASS, QUARTER_GLASS));
                    painted++;
                    continue;
                }
                if (frontSlope(triangle)) {
                    glazed += emitPane(result, surface, triangle, 1, 0, List.of(WINDSCREEN));
                    painted++;
                    continue;
                }
            }
            result.add(surface);
        }
        if (painted == 0 || glazed == 0)
            throw new IllegalStateException("Verified Kenney truck mesh lost its cab UV layout");
        return GlbMesh.authoredSurfaces(result);
    }

    private static boolean matchesTexture(String texture) {
        return "truck.png".equals(texture) || "truck_alien.png".equals(texture);
    }

    private static boolean sideWall(List<Vertex> triangle) {
        return triangle.stream().allMatch(v -> Math.abs(Math.abs(v.x()) - .415) < .001 &&
            v.u() >= -3.001 && v.u() <= -1.999 && v.v() >= -1.001 && v.v() <= -.38);
    }

    private static boolean frontSlope(List<Vertex> triangle) {
        return triangle.stream().allMatch(v ->
            v.z() >= -.823 && v.z() <= -.747 &&
            v.y() >= .534 && v.y() <= .781 &&
            v.u() >= -1.001 && v.u() <= -.660 && v.v() >= .700 && v.v() <= .805);
    }

    private record Point(double x, double y) {}

    private record Vertex(double x, double y, double z, double u, double v) {
        Vertex interpolate(Vertex other, double amount) {
            return new Vertex(x + (other.x - x) * amount, y + (other.y - y) * amount,
                z + (other.z - z) * amount, u + (other.u - u) * amount, v + (other.v - v) * amount);
        }
    }

    private static List<Vertex> vertices(GlbMesh.Surface surface) {
        GlbMesh.Triangle t = surface.triangle();
        return List.of(
            new Vertex(t.ax(), t.ay(), t.az(), surface.au(), surface.av()),
            new Vertex(t.bx(), t.by(), t.bz(), surface.bu(), surface.bv()),
            new Vertex(t.cx(), t.cy(), t.cz(), surface.cu(), surface.cv())
        );
    }

    private static List<Point> points(double... pixels) {
        var result = new ArrayList<Point>(pixels.length / 2);
        for (int i = 0; i < pixels.length; i += 2)
            result.add(new Point(pixels[i] / 128., pixels[i + 1] / 128.));
        return List.copyOf(result);
    }

    private static int emitPane(List<GlbMesh.Surface> output, GlbMesh.Surface surface, List<Vertex> original,
                                double uTile, double vTile, List<List<Point>> outlines) {
        List<List<Vertex>> painted = List.of(original);
        int numGlassTriangles = 0;
        for (var outline : outlines) {
            var nextPainted = new ArrayList<List<Vertex>>();
            for (var face : painted) {
                // A convex intersection followed by its complement creates a
                // frame and pane with identical vertices along their shared cut.
                List<Vertex> pane = face;
                for (int edge = 0; edge < outline.size() && pane.size() >= 3; edge++) {
                    Point start = outline.get(edge), end = outline.get((edge + 1) % outline.size());
                    pane = clip(pane, start, end, uTile, vTile, true);
                }
                if (pane.size() < 3) {
                    nextPainted.add(face);
                    continue;
                }
                var remainder = face;
                for (int edge = 0; edge < outline.size(); edge++) {
                    Point start = outline.get(edge), end = outline.get((edge + 1) % outline.size());
                    List<Vertex> frame = clip(remainder, start, end, uTile, vTile, false);
                    if (frame.size() >= 3) nextPainted.add(frame);
                    remainder = clip(remainder, start, end, uTile, vTile, true);
                }
                numGlassTriangles += triangulate(output, pane, surface, true);
            }
            painted = nextPainted;
        }
        if (numGlassTriangles == 0) output.add(surface);
        else for (List<Vertex> frame : painted) triangulate(output, frame, surface, false);
        return numGlassTriangles;
    }

    private static double distance(Vertex p, Point a, Point b, double uTile, double vTile) {
        return (b.x - a.x) * (p.v + vTile - a.y) - (b.y - a.y) * (p.u + uTile - a.x);
    }

    private static List<Vertex> clip(List<Vertex> input, Point a, Point b,
                                     double uTile, double vTile, boolean keepInside) {
        var result = new ArrayList<Vertex>();
        if (input.isEmpty()) return result;
        Vertex previous = input.get(input.size() - 1);
        double previousDistance = distance(previous, a, b, uTile, vTile);
        for (Vertex v : input) {
            double currentDistance = distance(v, a, b, uTile, vTile);
            boolean previousInside = keepInside ? previousDistance >= -EPSILON : previousDistance <= EPSILON;
            boolean currentInside = keepInside ? currentDistance >= -EPSILON : currentDistance <= EPSILON;
            if (currentInside != previousInside) {
                double ratio = previousDistance / (previousDistance - currentDistance);
                result.add(previous.interpolate(v, Math.max(0., Math.min(1., ratio))));
            }
            if (currentInside) result.add(v);
            previous = v;
            previousDistance = currentDistance;
        }
        return result;
    }

    private static int triangulate(List<GlbMesh.Surface> output, List<Vertex> face,
                                   GlbMesh.Surface old, boolean glass) {
        int emitted = 0;
        for (int i = 1; i + 1 < face.size(); i++) {
            Vertex a = face.get(0), b = face.get(i), c = face.get(i + 1);
            double ux = b.x - a.x, uy = b.y - a.y, uz = b.z - a.z;
            double vx = c.x - a.x, vy = c.y - a.y, vz = c.z - a.z;
            double x = uy * vz - uz * vy, y = uz * vx - ux * vz, z = ux * vy - uy * vx;
            if (x*x + y*y + z*z < 1e-16) continue;
            var t = new GlbMesh.Triangle((float)a.x,(float)a.y,(float)a.z,(float)b.x,(float)b.y,(float)b.z,
                (float)c.x,(float)c.y,(float)c.z,glass ? GLASS_RGB : old.triangle().rgb());
            output.add(glass ? new GlbMesh.Surface(t, null, 0,0,0,0,0,0,GLASS_RGB,
                GlbMesh.AlphaMode.BLEND, GLASS_OPACITY, .5f) :
                new GlbMesh.Surface(t, old.texture(),
                    (float)a.u,(float)a.v,(float)b.u,(float)b.v,(float)c.u,(float)c.v,
                    old.tintRgb(), old.alphaMode(), old.opacity(), old.alphaCutoff()));
            emitted++;
        }
        return emitted;
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
