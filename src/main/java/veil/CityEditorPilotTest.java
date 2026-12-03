package veil;

import java.util.ArrayList;
import java.util.List;

/** Loads actual city meshes and probes the installed pilot geometry. */
public final class CityEditorPilotTest {
    private static final double EPSILON = .0001;

    private record Point(double x, double y, double z) {
        Point minus(Point other) { return new Point(x - other.x, y - other.y, z - other.z); }
        double dot(Point other) { return x * other.x + y * other.y + z * other.z; }
        Point cross(Point other) {
            return new Point(y * other.z - z * other.y, z * other.x - x * other.z,
                x * other.y - y * other.x);
        }
    }

    private record Face(Point a, Point b, Point c) {}

    private static Point transform(CityEditorPilot.Placement part, float x, float y, float z) {
        double cosine = Math.cos(part.yaw());
        double sine = Math.sin(part.yaw());
        return new Point(part.x() + (x * cosine - z * sine) * part.scale(),
            part.elevation() + y * part.scale(), part.z() + (x * sine + z * cosine) * part.scale());
    }

    private static List<Face> worldFaces(CityEditorPilot.Placement part) throws Exception {
        return CityEditorParts.mesh(part.model()).triangles().stream().map(triangle -> new Face(
            transform(part, triangle.ax(), triangle.ay(), triangle.az()),
            transform(part, triangle.bx(), triangle.by(), triangle.bz()),
            transform(part, triangle.cx(), triangle.cy(), triangle.cz()))).toList();
    }

    /** Two-sided intersection independent of panel, opening and deck generators. */
    private static double firstHit(List<Face> mesh, Point origin, Point toward, double limit) {
        double closest = Double.POSITIVE_INFINITY;
        for (Face face : mesh) {
            Point ab = face.b.minus(face.a);
            Point ac = face.c.minus(face.a);
            Point cross = toward.cross(ac);
            double determinant = ab.dot(cross);
            if (Math.abs(determinant) < 1e-8) continue;
            Point offset = origin.minus(face.a);
            double u = offset.dot(cross) / determinant;
            if (u < -EPSILON || u > 1 + EPSILON) continue;
            Point area = offset.cross(ab);
            double v = toward.dot(area) / determinant;
            if (v < -EPSILON || u + v > 1 + EPSILON) continue;
            double distance = ac.dot(area) / determinant;
            if (distance > 1e-7 && distance <= limit) closest = Math.min(closest, distance);
        }
        return closest;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static double floorAt(List<Face> mesh, double x, double z, double originY,
                                  double depth) {
        return originY - firstHit(mesh, new Point(x, originY, z), new Point(0, -1, 0), depth);
    }

    private static void measure(CityEditorPilot.Kind kind) throws Exception {
        var blueprint = CityEditorPilot.build(kind);
        int columns = kind == CityEditorPilot.Kind.SHOP ? 2 : 3;
        require(blueprint.width() == columns * 3 && blueprint.depth() == 6,
            "Incorrect multi-bay footprint");
        require(blueprint.placements().size() == (kind == CityEditorPilot.Kind.SHOP ? 29 : 39),
            "Missing perimeter wall, floor, roof, or staircase");

        var scene = new ArrayList<Face>();
        var ground = new ArrayList<Face>();
        var upper = new ArrayList<Face>();
        var roof = new ArrayList<Face>();
        var treads = new ArrayList<Face>();
        int cuts = 0;
        for (var part : blueprint.placements()) {
            var faces = worldFaces(part);
            scene.addAll(faces);
            var role = CityEditorParts.find(part.model()).role();
            if (role == CityEditorParts.Role.STAIR) treads.addAll(faces);
            if (role == CityEditorParts.Role.FLOOR) {
                (part.elevation() == 0 ? ground : upper).addAll(faces);
                if (part.model().contains("-cut-")) cuts++;
            }
            if (role == CityEditorParts.Role.ROOF) roof.addAll(faces);
            for (Face face : faces) for (Point vertex : List.of(face.a, face.b, face.c))
                require(vertex.x >= -EPSILON && vertex.x <= blueprint.width() + EPSILON &&
                    vertex.y >= -EPSILON && vertex.y <= blueprint.height() + EPSILON &&
                    vertex.z >= -EPSILON && vertex.z <= blueprint.depth() + EPSILON,
                    "Actual mesh exceeds authoring envelope: " + part.model());
        }
        require(cuts == 2, "Shaft must span both adjacent floor bays");

        // Door passage stays clear at the measured walking floor, even at adult head height.
        for (double offset : new double[]{-.39, .01, .39}) {
            for (double y : new double[]{.25, 1.73, 2.05}) {
                double ray = firstHit(scene, new Point(blueprint.entryX() + offset,
                    blueprint.groundFloor() + y, -.35), new Point(0, 0, 1), .70);
                require(Double.isInfinite(ray), "Ground entry blocked by wall/floor geometry");
            }
        }
        require(Double.isFinite(firstHit(scene,
            new Point(blueprint.entryX() + .69, 1.6, -.35), new Point(0, 0, 1), .70)),
            "Ground entry has no supporting side wall");
        require(Double.isInfinite(firstHit(scene, new Point(1.51, blueprint.upperFloor() + 1.5, -.35),
            new Point(0, 0, 1), .70)), "Front upper window is painted shut");

        for (int col = 0; col < columns; col++) for (int row = 0; row < 2; row++) {
            double x = col * 3 + .34, z = row * 3 + .39;
            require(Math.abs(floorAt(ground, x, z, 1, 1) - blueprint.groundFloor()) < EPSILON,
                "Missing floor in a ground bay");
            require(Math.abs(floorAt(upper, x, z, 4, 2) - blueprint.upperFloor()) < EPSILON,
                "Missing floor outside shaft in an upper bay");
            require(Math.abs(floorAt(roof, x, z, 7, 2) - blueprint.height()) < EPSILON,
                "Roof does not cover a full room bay");
        }

        var stair = blueprint.stair();
        for (double z = stair.cutStartZ() + .025; z < stair.topZ() - .02; z += .13) {
            for (double side : new double[]{-.46, .001, .46}) {
                double x = stair.centerX() + side;
                require(!Double.isFinite(floorAt(upper, x, z, 3.26, .30)),
                    "Upper deck blocks the stair shaft, including the bay seam");
            }
        }
        double lastCovered = stair.cutStartZ() - .025;
        double underDeck = blueprint.upperFloor() - CityTraversal.DECK_THICKNESS;
        double tread = floorAt(treads, stair.centerX(), lastCovered, underDeck - .02, 3);
        require(Double.isFinite(tread) && underDeck - tread >= 2,
            "Last covered stair tread lacks two metres of headroom");
        double topTread = floorAt(treads, stair.centerX(), stair.topZ() - .025, 3.4, .5);
        require(Math.abs(topTread - blueprint.upperFloor()) < EPSILON,
            "Top tread does not meet the actual upper walking floor");
        for (double z : new double[]{stair.topZ() + .25, stair.landingEndZ() - .01}) {
            for (double offset : new double[]{-.28, .01, .28})
                require(Math.abs(floorAt(upper, stair.centerX() + offset, z, 3.6, .6) -
                    blueprint.upperFloor()) < EPSILON, "Upper landing is missing support");
        }
        require(blueprint.placementsAt(140, 150, .5).size() == blueprint.placements().size(),
            "Valid translated pilot fails");
        try {
            blueprint.placementsAt(Double.NaN, 0, 0);
            throw new AssertionError("Accepted non-finite transform");
        } catch (IllegalArgumentException expected) {
            // Expected rejection before any placements can be returned.
        }
        System.out.println("PASS " + kind + ": " + blueprint.placements().size() +
            " resolved parts, two stair cutouts, door/window clearance, two floors and roof");
    }

    public static void main(String[] args) throws Exception {
        for (CityEditorPilot.Kind kind : CityEditorPilot.Kind.values()) measure(kind);
        var part = CityEditorParts.find("city-stair-a-3800");
        var forward = CityEditorParts.socket(part, 1.5, .8, 0, 1, .21);
        var backward = CityEditorParts.socket(part, 1.5, 2.2, Math.PI, 1, .21);
        require(forward.equals(backward), "Rotated stairs occupy the same bay twice");
    }
}
