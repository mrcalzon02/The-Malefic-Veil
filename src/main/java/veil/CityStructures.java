package veil;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Realizes city collision with wall bays, roof decks and source building volumes. */
final class CityStructures {
    static final int BAY = CityLayout.SECTION;
    private static final int[] DX = {0, 1, 0, -1};
    private static final int[] DY = {-1, 0, 1, 0};
    private static final String PANEL_PREFIX = "city-wall-";
    private static final java.util.Map<String, GlbMesh> MESHES = new java.util.HashMap<>();

    private CityStructures() {}

    private static void add(List<World.UrbanProp> result, String model, double x, double y,
                            int side, double elevation) {
        result.add(new World.UrbanProp(model, x, y, side * Math.PI / 2, BAY, 0, elevation));
    }

    static void place(CityLayout city, CityLayout.Plot plot, List<World.UrbanProp> result) {
        var category = plot.template().category();
        int x0 = plot.x() * CityLayout.CELL, y0 = plot.y() * CityLayout.CELL;
        int x1 = plot.right() * CityLayout.CELL, y1 = plot.bottom() * CityLayout.CELL;
        boolean industrial = category == CityLayout.Category.RESOURCE;
        String family = industrial ? "b" : "a";
        var entrances = city.entrances(plot);

        // Each span represents three one-metre collision squares. Partial spans use
        // cut sections of the source flat wall with the original UV proportions.
        for (int side = 0; side < 4; side++) {
            boolean horizontal = side % 2 == 0;
            int lines = horizontal ? y1 - y0 : x1 - x0;
            int span = horizontal ? x1 - x0 : y1 - y0;
            for (int line = 0; line < lines; line++) {
                for (int start = 0; start < span; start += BAY) {
                    int mask = 0;
                    for (int offset = 0; offset < BAY; offset++) {
                        int x = x0 + (horizontal ? start + offset : line);
                        int y = y0 + (horizontal ? line : start + offset);
                        if (city.tile(x, y) != 0 && city.tile(x + DX[side], y + DY[side]) == 0) {
                            int local = side < 2 ? offset : BAY - 1 - offset;
                            mask |= 1 << local;
                        }
                    }
                    double x = x0 + (horizontal ? start + 1.5 : line + .5 + DX[side] * .5);
                    double y = y0 + (horizontal ? line + .5 + DY[side] * .5 : start + 1.5);
                    boolean doorway = false;
                    if ((mask & 2) == 0) for (var entrance : entrances) {
                        if (entrance.width() == 1 && entrance.side().ordinal() == side
                            && entrance.x() == x && entrance.y() == y) {
                            doorway = true;
                            break;
                        }
                    }
                    if (mask != 0 || doorway)
                        add(result, panelName(family, mask, doorway), x, y, side, 0);
                }
            }
        }

        if (category == CityLayout.Category.OPEN) return;
        int columns = (x1 - x0) / BAY, rows = (y1 - y0) / BAY;
        long choice = World.mix(city.seed() ^ ((long)x0 << 32) ^ y0);
        int variant = plot.template().variant();
        boolean safe = category == CityLayout.Category.SAFE;
        int roofRows = safe ? rows : industrial ? Math.max(1, rows - 1)
            : variant == 3 ? 0 : Math.max(1, rows / 2);
        // Roof damage removes a continuous strip, leaving an identifiable covered area.
        // Lower roof and upper sections use the same grid and meet at exactly 3 m.
        for (int row = 0; row < roofRows; row++) {
            for (int col = 0; col < columns; col++) {
                double x = x0 + (col + .5) * BAY, y = y0 + (row + .5) * BAY;
                add(result, "city-roof-" + family, x, y, 0, 2.79);
            }
        }
        if (roofRows == 0 || (!safe && !industrial) || (choice & 3) != 0) return;
        // Upper buildings are whole source cubes on a continuous roof deck. A
        // neighboring covered bay forms an open terrace supported by that deck.
        int mass = Math.min(columns - 1, 2);
        for (int col = 0; col <= mass; col++) {
            String model = "wall-" + family + (col == mass ? "-open" : "");
            add(result, model, x0 + (col + .5) * BAY, y0 + 1.5, 0, BAY);
        }
    }

    private static String panelName(String family, int mask, boolean doorway) {
        String section = Integer.toString(mask);
        if (doorway) section = mask == 5 ? "door" : "door-" + mask;
        return PANEL_PREFIX + family + "-" + section;
    }

    static boolean isPanel(String id) {
        return id.matches("city-wall-[ab]-([1-7]|door(-[014])?)");
    }

    static boolean isDeck(String id) {
        return id.equals("city-roof-a") || id.equals("city-roof-b");
    }

    static boolean hasRoof(String model, double elevation) {
        return model.startsWith("roof-") || model.equals("wall-b-roof")
            || isDeck(model)
            || ((model.equals("wall-a") || model.equals("wall-b")
                || model.equals("wall-a-open") || model.equals("wall-b-open")) && elevation >= BAY);
    }

    static synchronized GlbMesh mesh(String id) throws IOException {
        GlbMesh cached = MESHES.get(id);
        if (cached != null) return cached;
        GlbMesh mesh = isDeck(id) ? deck(id.endsWith("-b")) : panel(id);
        MESHES.put(id, mesh);
        return mesh;
    }

    private static GlbMesh deck(boolean industrial) throws IOException {
        String roofTexture = industrial ? "roof_plates.png" : "roof.png";
        var source = GlbMesh.asset(industrial ? "wall-b-roof" : "wall-a-roof");
        var top = source.surfaces().stream().filter(face -> roofTexture.equals(face.texture()))
            .findFirst().orElseThrow(() -> new IOException("City deck roof texture is unavailable"));
        var slab = source.surfaces().stream().filter(face -> "concrete.png".equals(face.texture()))
            .findFirst().orElse(top);
        final float r = .5f, h = .07f, inset = .499f;
        final float[][] v = {{-inset,0,-inset},{inset,0,-inset},{inset,0,inset},{-inset,0,inset},
            {-r,h,-r},{r,h,-r},{r,h,r},{-r,h,r}};
        final int[][] quads = {{4,7,6,5},{0,1,2,3},{0,4,5,1},{1,5,6,2},{2,6,7,3},{3,7,4,0}};
        var surfaces = new ArrayList<GlbMesh.Surface>();
        for (int i = 0; i < quads.length; i++) {
            int[] q = quads[i];
            var finish = i == 0 ? top : slab;
            float farV = i < 2 ? .99f : .08f;
            addDeckFace(surfaces, finish, v[q[0]], v[q[1]], v[q[2]], .01f,.01f,.99f,.01f,.99f,farV);
            addDeckFace(surfaces, finish, v[q[0]], v[q[2]], v[q[3]], .01f,.01f,.99f,farV,.01f,farV);
        }
        return GlbMesh.authoredSurfaces(surfaces);
    }

    private static void addDeckFace(List<GlbMesh.Surface> surfaces, GlbMesh.Surface finish,
                                    float[] a, float[] b, float[] c, float au, float av,
                                    float bu, float bv, float cu, float cv) {
        var triangle = new GlbMesh.Triangle(a[0],a[1],a[2],b[0],b[1],b[2],c[0],c[1],c[2],
            finish.triangle().rgb());
        surfaces.add(new GlbMesh.Surface(triangle,finish.texture(),au,av,bu,bv,cu,cv,finish.tintRgb()));
    }

    private static GlbMesh panel(String id) throws IOException {
        if (!isPanel(id)) throw new IOException("Unknown city wall: " + id);
        String[] parts = id.split("-");
        boolean doorway = parts[3].equals("door");
        int mask = parts.length == 5 ? Integer.parseInt(parts[4]) :
            doorway ? 5 : Integer.parseInt(parts[3]);
        GlbMesh original = GlbMesh.asset("wall-" + parts[2] + "-flat");
        List<GlbMesh.Surface> surfaces = new ArrayList<>();
        int runStart = 0;
        while (runStart < BAY) {
            if ((mask & (1 << runStart)) == 0) {
                runStart++;
                continue;
            }
            int runEnd = runStart + 1;
            while (runEnd < BAY && (mask & (1 << runEnd)) != 0) runEnd++;
            addClipped(surfaces, original, runStart / 3f - .5f, runEnd / 3f - .5f, 0);
            runStart = runEnd;
        }
        if (doorway) addClipped(surfaces, original, -1f / 6f, 1f / 6f, .7f);
        return GlbMesh.authoredSurfaces(surfaces);
    }

    private record Vertex(float x, float y, float z, float u, float v) {
        Vertex interpolate(Vertex other, float ratio) {
            return new Vertex(x + (other.x - x) * ratio, y + (other.y - y) * ratio,
                z + (other.z - z) * ratio, u + (other.u - u) * ratio, v + (other.v - v) * ratio);
        }
    }

    private static void addClipped(List<GlbMesh.Surface> output, GlbMesh original,
                                   float left, float right, float sill) {
        for (var surface : original.surfaces()) {
            var t = surface.triangle();
            var polygon = List.of(new Vertex(t.ax(), t.ay(), t.az(), surface.au(), surface.av()),
                new Vertex(t.bx(), t.by(), t.bz(), surface.bu(), surface.bv()),
                new Vertex(t.cx(), t.cy(), t.cz(), surface.cu(), surface.cv()));
            polygon = clip(polygon, left, true, true);
            polygon = clip(polygon, right, true, false);
            if (sill > 0) polygon = clip(polygon, sill, false, true);
            for (int i = 1; i + 1 < polygon.size(); i++) {
                Vertex a = polygon.get(0), b = polygon.get(i), c = polygon.get(i + 1);
                float area = (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x);
                if (Math.abs(area) < 1e-7f) continue;
                var face = new GlbMesh.Triangle(a.x, a.y, a.z, b.x, b.y, b.z, c.x, c.y, c.z, t.rgb());
                output.add(new GlbMesh.Surface(face, surface.texture(), a.u, a.v, b.u, b.v,
                    c.u, c.v, surface.tintRgb()));
            }
        }
    }

    private static List<Vertex> clip(List<Vertex> vertices, float edge, boolean alongX, boolean keepAbove) {
        if (vertices.isEmpty()) return vertices;
        List<Vertex> result = new ArrayList<>();
        Vertex a = vertices.get(vertices.size() - 1);
        for (Vertex b : vertices) {
            float aCoord = alongX ? a.x : a.y, bCoord = alongX ? b.x : b.y;
            boolean aInside = keepAbove ? aCoord >= edge : aCoord <= edge;
            boolean bInside = keepAbove ? bCoord >= edge : bCoord <= edge;
            if (aInside != bInside) result.add(a.interpolate(b, (edge - aCoord) / (bCoord - aCoord)));
            if (bInside) result.add(b);
            a = b;
        }
        return result;
    }
}
