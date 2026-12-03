package veil;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Realizes city collision with wall bays, roof decks and source building volumes. */
final class CityStructures {
    static final int BAY = CityLayout.SECTION;
    private static final int[] DX = {0, 1, 0, -1};
    private static final int[] DY = {-1, 0, 1, 0};
    private static final double DECK_THICKNESS = CityTraversal.DECK_THICKNESS;
    private static final String PANEL_PREFIX = "city-wall-";
    private static final java.util.Map<String, GlbMesh> MESHES = new java.util.HashMap<>();

    private CityStructures() {}

    private static void add(List<World.UrbanProp> result, String model, double x, double y,
                            int side, double elevation) {
        result.add(new World.UrbanProp(model, x, y, side * Math.PI / 2, BAY, 0, elevation));
    }

    static void place(CityLayout city, CityLayout.Plot plot, CityTraversal traversal,
                      List<World.UrbanProp> result) {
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
                    String model = null;
                    if ((mask & 2) == 0) for (var entrance : entrances) {
                        if (entrance.side().ordinal() != side) continue;
                        if (entrance.width() == 1 && entrance.x() == x && entrance.y() == y) {
                            model = panelName(family, mask, true);
                            break;
                        }
                        if ("a".equals(family) && mask == 4 && side == CityLayout.Side.SOUTH.ordinal()
                                && entrance.equals(CityOpeningEdit.WIDENED_ENTRANCE)
                                && entrance.x() == x + .5 && entrance.y() == y) {
                            model = CityOpeningEdit.WIDENED_MODEL;
                            break;
                        }
                    }
                    if (model != null || mask != 0)
                        add(result, model != null ? model : panelName(family, mask, false), x, y, side, 0);
                }
            }
        }

        var rooms = traversal.rooms(plot);
        var stairs = traversal.stairs(plot);
        if (rooms.isEmpty()) return;
        int front = CityTraversal.frontage(city, plot);
        long choice = upperWallChoice(city, plot);
        for (int level = 0; level < rooms.size(); level++) {
            var room = rooms.get(level);
            var above = level + 1 < rooms.size() ? rooms.get(level + 1) : null;
            var flight = level < stairs.size() ? stairs.get(level) : null;
            Bays floor = bays(room);
            addDecks(result, family, floor, room.level()+1, above, flight);
            if (room.level() > 0) addUpperWalls(result, family, floor, room.level(), front, choice);
            if (room.level() == 0 && above != null && !floor.equals(bays(above)))
                addTerrace(result, family, floor, bays(above), front);
            if (flight != null) addStair(result, family, flight);
        }
    }

    private static Bays bays(CityTraversal.Room room) {
        return new Bays((int)room.minX(), (int)room.minY(),
            (int)(room.maxX()-room.minX())/BAY, (int)(room.maxY()-room.minY())/BAY);
    }

    /** Roof and upper-storey geometry follows the existing lot archetype. */
    static int storeys(CityLayout.Plot plot) {
        int variant = plot.template().variant();
        boolean larger = plot.template().footprint().width() >= 2 &&
            plot.template().footprint().height() >= 2;
        return switch (plot.template().category()) {
            case OPEN -> 0;
            case SAFE -> switch (variant) {
                case 0, 3 -> 1;                           // Guard and garage buildings
                case 2, 7 -> larger ? 3 : 2;              // Hospital and operations
                default -> 2;                            // Residences, shops and ranger stations
            };
            case RESOURCE -> switch (variant) {
                case 0, 6 -> 1;                           // Salvage and scrapyards
                default -> 2;                            // Market, warehouse and industrial lofts
            };
            case HAZARD -> switch (variant) {
                case 0 -> larger ? 3 : 2;                 // Infested tenements
                case 2, 4, 7 -> 2;                        // Chemical store, clinic and lab
                default -> 1;
            };
        };
    }

    private record Bays(int x, int y, int columns, int rows) {
        double centerX(int col) { return x + (col + .5) * BAY; }
        double centerY(int row) { return y + (row + .5) * BAY; }
        boolean contains(double centerX, double centerY) {
            return centerX >= x && centerX < x + columns * BAY &&
                centerY >= y && centerY < y + rows * BAY;
        }
    }

    private static void addDecks(List<World.UrbanProp> result, String family, Bays floor, int level,
                                 CityTraversal.Room above, CityTraversal.Stair flight) {
        for (int row = 0; row < floor.rows(); row++) for (int col = 0; col < floor.columns(); col++) {
            double x = floor.centerX(col), y = floor.centerY(row);
            String model = "city-roof-" + family;
            if (above != null && above.contains(x,y,0)) model += "-floor";
            if (flight != null) model = deckOpening(model, flight, x, y);
            add(result, model, x, y, 0, level * BAY - DECK_THICKNESS);
        }
    }

    static String deckOpening(String model, CityTraversal.Stair flight, double x, double y) {
        double radius = CityTraversal.STAIR_WIDTH / 2;
        double startX = flight.worldX(CityTraversal.HEADROOM_START,-radius);
        double startY = flight.worldY(CityTraversal.HEADROOM_START,-radius);
        double endX = flight.worldX(flight.run(),radius);
        double endY = flight.worldY(flight.run(),radius);
        double left = x - BAY / 2.0, top = y - BAY / 2.0;
        int x0 = cutCoordinate(Math.min(startX,endX)-left);
        int y0 = cutCoordinate(Math.min(startY,endY)-top);
        int x1 = cutCoordinate(Math.max(startX,endX)-left);
        int y1 = cutCoordinate(Math.max(startY,endY)-top);
        return x0 < x1 && y0 < y1 ? model+"-cut-"+x0+"_"+y0+"_"+x1+"_"+y1 : model;
    }

    private static int cutCoordinate(double coordinate) {
        return (int)Math.round(1000*Math.max(0,Math.min(BAY,coordinate)));
    }

    private static void addStair(List<World.UrbanProp> result, String family, CityTraversal.Stair flight) {
        String mesh = "city-stair-"+family+"-"+Math.round(flight.run()*1000);
        result.add(new World.UrbanProp(mesh,flight.x(),flight.y(),flight.heading(),1,0,flight.lowerElevation()));
    }

    record UpperBay(int level, CityLayout.Side side, int index, World.UrbanProp prop) {}

    /** Upper bays count west to east on horizontal edges, north to south on vertical edges. */
    static List<UpperBay> upperFacadeBays(CityLayout city, CityLayout.Plot plot, CityTraversal traversal) {
        var result = new ArrayList<UpperBay>();
        String family = plot.template().category() == CityLayout.Category.RESOURCE ? "b" : "a";
        int front = CityTraversal.frontage(city, plot);
        long choice = upperWallChoice(city, plot);
        for (var room : traversal.rooms(plot)) {
            if (room.level() == 0) continue;
            Bays floor = bays(room);
            for (var side : CityLayout.Side.values()) {
                for (int i = 0; i < upperBayCount(floor, side.ordinal()); i++)
                    result.add(new UpperBay(room.level(), side, i,
                        upperWall(family, floor, room.level(), front, choice, side.ordinal(), i)));
            }
        }
        return result;
    }

    private static long upperWallChoice(CityLayout city, CityLayout.Plot plot) {
        int x = plot.x() * CityLayout.CELL, y = plot.y() * CityLayout.CELL;
        return World.mix(city.seed() ^ ((long)x << 32) ^ y);
    }

    private static int upperBayCount(Bays floor, int side) {
        return side % 2 == 0 ? floor.columns() : floor.rows();
    }

    private static World.UrbanProp upperWall(String family, Bays floor, int level,
                                             int front, long choice, int side, int index) {
        // Avoid coincident faces between neighboring lots.
        double inset = .015;
        boolean horizontal = side % 2 == 0;
        double x = horizontal ? floor.centerX(index) :
            floor.x() + (side == 1 ? floor.columns() * BAY - inset : inset);
        double y = horizontal ? floor.y() + (side == 2 ? floor.rows() * BAY - inset : inset)
            : floor.centerY(index);
        boolean window = side == front || ((index + side + level + choice) & 1) == 0;
        String model = window ? "city-upper-" + family + "-window" : PANEL_PREFIX + family + "-7";
        return new World.UrbanProp(model, x, y, side * Math.PI / 2, BAY, 0, level * BAY);
    }

    private static void addUpperWalls(List<World.UrbanProp> result, String family, Bays floor,
                                      int level, int front, long choice) {
        for (int side = 0; side < 4; side++)
            for (int i = 0; i < upperBayCount(floor, side); i++)
                result.add(upperWall(family, floor, level, front, choice, side, i));
    }

    private static void addTerrace(List<World.UrbanProp> result, String family, Bays deck, Bays wing, int front) {
        // One stock covered section reads as an awning on the exposed lower deck.
        int col = front == 1 ? 0 : front == 3 ? deck.columns() - 1 : deck.columns() / 2;
        int row = front == 0 ? deck.rows() - 1 : front == 2 ? 0 : deck.rows() / 2;
        double x = deck.centerX(col), y = deck.centerY(row);
        if (!wing.contains(x, y)) add(result, "wall-" + family + "-open", x, y, front, BAY);
    }

    private static String panelName(String family, int mask, boolean doorway) {
        String section = Integer.toString(mask);
        if (doorway) section = mask == 5 ? "door" : "door-" + mask;
        return PANEL_PREFIX + family + "-" + section;
    }

    static boolean isPanel(String id) {
        id = CityParcelKit.seededModel(id);
        return CityOpeningEdit.WIDENED_MODEL.equals(id) || id.matches("city-wall-[ab]-([1-7]|door(-[014])?)");
    }

    static boolean isUpperWindow(String id) {
        id = CityParcelKit.seededModel(id);
        return id.equals("city-upper-a-window") || id.equals("city-upper-b-window");
    }

    static boolean isDeck(String id) {
        return id.startsWith("city-roof-a") || id.startsWith("city-roof-b");
    }

    static boolean isStair(String id) {
        return id.startsWith("city-stair-a-") || id.startsWith("city-stair-b-");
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
        String seeded = CityParcelKit.seededModel(id);
        GlbMesh mesh = !id.equals(seeded) ? CityParcelKit.finish(id, mesh(seeded)) :
            isDeck(id) ? deck(id) : isStair(id) ? stairs(id) :
                isUpperWindow(id) ? upperWindow(id) : panel(id);
        MESHES.put(id, mesh);
        return mesh;
    }

    private static GlbMesh upperWindow(String id) throws IOException {
        String family = id.equals("city-upper-a-window") ? "a" : "b";
        GlbMesh window = GlbMesh.asset("wall-" + family + "-flat-window");
        // The stock pane is an opaque painted quad. Keep the original frame and
        // exterior atlas, leaving a real opening behind the frame.
        return GlbMesh.authoredSurfaces(window.surfaces().stream()
            .filter(surface -> !"windows.png".equals(surface.texture())).toList());
    }

    private static GlbMesh deck(String id) throws IOException {
        boolean industrial = id.startsWith("city-roof-b");
        String roofTexture = industrial ? "roof_plates.png" : "roof.png";
        var source = GlbMesh.asset(industrial ? "wall-b-roof" : "wall-a-roof");
        var top = source.surfaces().stream().filter(face -> roofTexture.equals(face.texture()))
            .findFirst().orElseThrow(() -> new IOException("City deck roof texture is unavailable"));
        var slab = source.surfaces().stream().filter(face -> "concrete.png".equals(face.texture()))
            .findFirst().orElse(top);
        if (id.contains("-floor")) top = slab;
        var surfaces = new ArrayList<GlbMesh.Surface>();
        int cut = id.indexOf("-cut-");
        if (cut < 0) {
            slab(surfaces,top,slab,-.5f,-.5f,.5f,.5f);
        } else {
            var coords = id.substring(cut+5).split("_");
            float x0 = parseCut(coords[0]), z0 = parseCut(coords[1]);
            float x1 = parseCut(coords[2]), z1 = parseCut(coords[3]);
            slab(surfaces,top,slab,-.5f,-.5f,x0,.5f);
            slab(surfaces,top,slab,x1,-.5f,.5f,.5f);
            slab(surfaces,top,slab,x0,-.5f,x1,z0);
            slab(surfaces,top,slab,x0,z1,x1,.5f);
        }
        return GlbMesh.authoredSurfaces(surfaces);
    }

    private static float parseCut(String value) {
        return Integer.parseInt(value) / (1000f * BAY) - .5f;
    }

    private static final int[][] BOX_QUADS = {{4,7,6,5},{0,1,2,3},{0,4,5,1},{1,5,6,2},{2,6,7,3},{3,7,4,0}};

    private static void slab(List<GlbMesh.Surface> surfaces, GlbMesh.Surface top, GlbMesh.Surface slab,
                             float x0, float z0, float x1, float z1) {
        if (x0>=x1 || z0>=z1) return;
        float h = (float)(DECK_THICKNESS / BAY);
        float[][] v = {{x0,0,z0},{x1,0,z0},{x1,0,z1},{x0,0,z1},
            {x0,h,z0},{x1,h,z0},{x1,h,z1},{x0,h,z1}};
        for (int i = 0; i < BOX_QUADS.length; i++) {
            int[] q = BOX_QUADS[i];
            var finish = i == 0 ? top : slab;
            if (i < 2) {
                var a = v[q[0]]; var b = v[q[1]]; var c = v[q[2]]; var d = v[q[3]];
                addDeckFace(surfaces,finish,a,b,c,a[0]+.5f,a[2]+.5f,b[0]+.5f,b[2]+.5f,c[0]+.5f,c[2]+.5f);
                addDeckFace(surfaces,finish,a,c,d,a[0]+.5f,a[2]+.5f,c[0]+.5f,c[2]+.5f,d[0]+.5f,d[2]+.5f);
            } else {
                addDeckFace(surfaces,finish,v[q[0]],v[q[1]],v[q[2]],0,0,1,0,1,.07f);
                addDeckFace(surfaces,finish,v[q[0]],v[q[2]],v[q[3]],0,0,1,.07f,0,.07f);
            }
        }
    }

    private static GlbMesh stairs(String id) throws IOException {
        float run = Integer.parseInt(id.substring(id.lastIndexOf('-')+1)) / 1000f;
        float half = (float)CityTraversal.STAIR_WIDTH / 2;
        boolean industrial = id.startsWith("city-stair-b");
        var source = GlbMesh.asset(industrial ? "wall-b-roof" : "wall-a-roof");
        var concrete = surface(source,"concrete.png");
        var metal = surface(GlbMesh.asset("wall-b-flat-window"),"metal.png");
        var treads = industrial ? surface(source,"roof_plates.png") : concrete;
        var surfaces = new ArrayList<GlbMesh.Surface>();
        int treadsCount = 16;
        for (int step = 0; step < treadsCount; step++) {
            float z0 = run * step / treadsCount, z1 = run * (step+1) / treadsCount;
            float height = (step+1) * BAY / (float)treadsCount;
            box(surfaces,treads,concrete,-half,half,z0,z1,0,0,height,height);
        }
        for (int side : new int[]{-1,1}) {
            float x = side * (half + .022f);
            box(surfaces,metal,metal,x-.028f,x+.028f,0,run,.83f,BAY+.83f,.89f,BAY+.89f);
            for (float p : new float[]{0, run/3, 2*run/3, run-.06f}) {
                float height = BAY * p / run;
                box(surfaces,metal,metal,x-.025f,x+.025f,p,p+.052f,height,height,height+.91f,height+.91f);
            }
            float edge = (float)CityTraversal.HEADROOM_START;
            box(surfaces,metal,metal,x-.026f,x+.026f,edge,run,BAY+.86f,BAY+.86f,BAY+.92f,BAY+.92f);
            for (float p : new float[]{edge,(edge+run)/2,run-.06f})
                box(surfaces,metal,metal,x-.025f,x+.025f,p,p+.052f,BAY,BAY,BAY+.92f,BAY+.92f);
        }
        float front = (float)CityTraversal.HEADROOM_START;
        box(surfaces,metal,metal,-half-.07f,half+.07f,front-.026f,front+.026f,
            BAY+.86f,BAY+.86f,BAY+.92f,BAY+.92f);
        return GlbMesh.authoredSurfaces(surfaces);
    }

    private static GlbMesh.Surface surface(GlbMesh mesh, String texture) throws IOException {
        return mesh.surfaces().stream().filter(face -> texture.equals(face.texture()))
            .findFirst().orElseThrow(() -> new IOException("Missing city stair material "+texture));
    }

    private static void box(List<GlbMesh.Surface> surfaces,GlbMesh.Surface top,GlbMesh.Surface side,
                             float x0,float x1,float z0,float z1,float lo0,float lo1,float hi0,float hi1) {
        float[][] v = {{x0,lo0,z0},{x1,lo0,z0},{x1,lo1,z1},{x0,lo1,z1},
            {x0,hi0,z0},{x1,hi0,z0},{x1,hi1,z1},{x0,hi1,z1}};
        for (int i = 0; i < BOX_QUADS.length; i++) {
            int[] q = BOX_QUADS[i];
            var finish = i == 0 ? top : side;
            // Project at metre scale across the full flight. Adjacent treads,
            // risers and cheek panels share the same texture origin.
            int u = i < 3 || i == 4 ? 0 : 2;
            int w = i < 2 ? 2 : 1;
            var a = v[q[0]]; var b = v[q[1]]; var c = v[q[2]]; var d = v[q[3]];
            addDeckFace(surfaces,finish,a,b,c,a[u],a[w],b[u],b[w],c[u],c[w]);
            addDeckFace(surfaces,finish,a,c,d,a[u],a[w],c[u],c[w],d[u],d[w]);
        }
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
        if (CityOpeningEdit.WIDENED_MODEL.equals(id)) {
            var original = GlbMesh.asset("wall-a-flat");
            var surfaces = new ArrayList<GlbMesh.Surface>();
            // A south-facing panel's local +X points west. Keep its western jamb
            // and the 2.10 m lintel over the newly widened two-metre opening.
            addClipped(surfaces, original, 1f / 6f, .5f, 0);
            addClipped(surfaces, original, -.5f, 1f / 6f, .7f);
            return GlbMesh.authoredSurfaces(surfaces);
        }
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
