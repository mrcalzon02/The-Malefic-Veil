package veil;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Deterministic plot library, road graph, tiling and collision connectivity acceptance. */
public final class CityLayoutTest {
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    private static boolean allFloorsConnected(CityLayout map){
        int n=World.SIZE;
        boolean[][] seen=new boolean[n][n];
        ArrayDeque<Integer> queue=new ArrayDeque<>();
        queue.add(n+1);seen[1][1]=true;
        int[] dx={1,-1,0,0},dy={0,0,1,-1};
        while(!queue.isEmpty()){
            int p=queue.removeFirst(),x=p/n,y=p%n;
            for(int i=0;i<4;i++){
                int nx=x+dx[i],ny=y+dy[i];
                if(nx<1||ny<1||nx>=n-1||ny>=n-1||seen[nx][ny]||map.tile(nx,ny)!=0)continue;
                seen[nx][ny]=true;queue.addLast(nx*n+ny);
            }
        }
        for(int x=1;x<n-1;x++)for(int y=1;y<n-1;y++)
            if(map.tile(x,y)==0&&!seen[x][y])return false;
        return true;
    }
    private static void roadsConnected(CityLayout map){
        Set<Integer> encountered=new HashSet<>();
        ArrayDeque<Integer> queue=new ArrayDeque<>();
        CityLayout.Road first=map.roadTiles().get(0);
        queue.add(first.x()*CityLayout.GRID+first.y());
        while(!queue.isEmpty()){
            int p=queue.removeFirst(),x=p/CityLayout.GRID,y=p%CityLayout.GRID;
            if(!encountered.add(p))continue;
            int[][] neighbors={{x-1,y},{x+1,y},{x,y-1},{x,y+1}};
            for(int[] q:neighbors)if(map.road(q[0],q[1]))queue.add(q[0]*CityLayout.GRID+q[1]);
        }
        check(encountered.size()==map.roadTiles().size(),"disconnected road graph");
    }
    private static void testStreetFrontage(long seed) {
        CityLayout map = CityLayout.generate(seed, CityLayout.Version.FRONTAGE);
        CityLayout legacy = CityLayout.generate(seed);
        boolean[][] occupied = new boolean[CityLayout.GRID][CityLayout.GRID];
        Set<CityLayout.Category> standard = new HashSet<>();
        for (CityLayout.Road road : map.roadTiles()) {
            check(!occupied[road.x()][road.y()], "Duplicate road for seed " + seed);
            occupied[road.x()][road.y()] = true;
            int expected = (map.road(road.x(), road.y() - 1) ? 1 : 0)
                | (map.road(road.x() + 1, road.y()) ? 2 : 0)
                | (map.road(road.x(), road.y() + 1) ? 4 : 0)
                | (map.road(road.x() - 1, road.y()) ? 8 : 0);
            check(road.connections() == expected, "Stale intersection after adding an access lane");
        }
        for (CityLayout.Road original : legacy.roadTiles())
            check(map.road(original.x(), original.y()), "Frontage planner removed an existing street");
        for (CityLayout.Plot plot : map.plots()) {
            if (plot.template().footprint().equals(new CityLayout.Footprint(2, 2)))
                standard.add(plot.template().category());
            for (int x = plot.x(); x < plot.right(); x++) {
                for (int y = plot.y(); y < plot.bottom(); y++) {
                    check(!occupied[x][y], "Overlapping frontage plots or roads for seed " + seed);
                    occupied[x][y] = true;
                }
            }
            List<CityLayout.Frontage> fronts = map.frontages(plot);
            check(!fronts.isEmpty(), "Streetless plot for seed " + seed + ": " + plot);
            List<CityLayout.Entrance> doors = map.entrances(plot);
            if (plot.template().category() == CityLayout.Category.OPEN) {
                check(doors.isEmpty(), "A public open lot has a building door");
                continue;
            }
            check(doors.size() == 1, "Expected one declared doorway from the street");
            CityLayout.Entrance door = doors.get(0);
            check(door.roadFacing() && door.width() == 1, "Invalid doorway contract");
            check(fronts.contains(new CityLayout.Frontage(door.side(), door.x(), door.y())),
                "Door is outside its declared frontage slots");
            int x = (int)door.x(), y = (int)door.y();
            int insideX = x - (door.side() == CityLayout.Side.EAST ? 1 : 0);
            int insideY = y - (door.side() == CityLayout.Side.SOUTH ? 1 : 0);
            int outsideX = x - (door.side() == CityLayout.Side.WEST ? 1 : 0);
            int outsideY = y - (door.side() == CityLayout.Side.NORTH ? 1 : 0);
            check(map.tile(insideX, insideY) == 0 && map.tile(outsideX, outsideY) == 0,
                "Blocked building doorway for seed " + seed + ": " + plot);
            check(map.road(outsideX / CityLayout.CELL, outsideY / CityLayout.CELL),
                "Door doesn't face a connected public road");
            int x0 = plot.x() * CityLayout.CELL, x1 = plot.right() * CityLayout.CELL - 1;
            int y0 = plot.y() * CityLayout.CELL, y1 = plot.bottom() * CityLayout.CELL - 1;
            for (int tx = x0; tx <= x1; tx++) {
                for (int ty = y0; ty <= y1; ty++) {
                    if (tx != x0 && tx != x1 && ty != y0 && ty != y1) continue;
                    boolean doorway = tx == insideX && ty == insideY;
                    check((map.tile(tx, ty) == 0) == doorway,
                        "Unexpected exterior wall gap/closure for seed " + seed + " at " + tx + "," + ty);
                }
            }
        }
        for (boolean[] row : occupied)
            for (boolean claimed : row) check(claimed, "Unassigned land for seed " + seed);
        check(standard.size() == 4, "Missing a standard plot category for seed " + seed);
        check(allFloorsConnected(map), "Disconnected frontage city floor: " + seed);
        roadsConnected(map);
    }

    private static void testApproachesStayClear(long seed) {
        World world = new World(seed, CityLayout.Version.FRONTAGE);
        for (CityLayout.Plot plot : world.city.plots()) {
            for (CityLayout.Entrance door : world.city.entrances(plot)) {
                int dx = door.side() == CityLayout.Side.WEST ? 1 : door.side() == CityLayout.Side.EAST ? -1 : 0;
                int dy = door.side() == CityLayout.Side.NORTH ? 1 : door.side() == CityLayout.Side.SOUTH ? -1 : 0;
                for (double depth = -.75; depth <= 1.75; depth += .25) {
                    check(world.canWalk(door.x() + depth * dx, door.y() + depth * dy),
                        "A physical prop or wall blocks the front door for seed " + seed + ": " + door);
                }
            }
        }
    }

    public static void main(String[] unused){
        check(CityLayout.templateCount()>=100,"plot library must offer at least 100 authored definitions");
        for(CityLayout.Category type:CityLayout.Category.values())
            check(CityLayout.templates(new CityLayout.Footprint(2,2),type).size()>=3,
                "missing 2x2 category variants: "+type);
        long[] seeds={0,1,-1,42,567,20261020L,Long.MIN_VALUE,Long.MAX_VALUE};
        Set<String> maps=new HashSet<>();
        for(long seed:seeds){
            CityLayout map=CityLayout.generate(seed),same=CityLayout.generate(seed);
            check(map.plots().equals(same.plots())&&map.roadTiles().equals(same.roadTiles()),"nondeterministic placements");
            boolean[][] occupied=new boolean[CityLayout.GRID][CityLayout.GRID];
            int standard=0;
            Set<CityLayout.Category> types=new HashSet<>();
            for(CityLayout.Road road:map.roadTiles()){
                check(!occupied[road.x()][road.y()],"road duplicated");
                occupied[road.x()][road.y()]=true;
            }
            for(CityLayout.Plot lot:map.plots()){
                CityLayout.Template part=lot.template();
                if(part.footprint().equals(new CityLayout.Footprint(2,2))){standard++;types.add(part.category());}
                for(int x=lot.x();x<lot.right();x++)for(int y=lot.y();y<lot.bottom();y++){
                    check(!occupied[x][y],"overlap at "+x+","+y);
                    occupied[x][y]=true;
                    check(map.categoryAt(x*CityLayout.CELL,y*CityLayout.CELL)==part.category(),"incorrect plot tagging");
                }
            }
            for(int x=0;x<CityLayout.GRID;x++)for(int y=0;y<CityLayout.GRID;y++)
                check(occupied[x][y],"unassigned map cell");
            check(standard>=4,"not enough standard 2x2 lots");
            check(types.size()==4,"2x2 layouts lack all four playable categories");
            for(int x=0;x<World.SIZE;x++)for(int y=0;y<World.SIZE;y++)
                check(map.tile(x,y)==same.tile(x,y),"non-deterministic walls");
            // The entire 132x132 city, including visually vacant/ruined/open
            // parcels, is world-owned. Walkable never means constructible.
            for(int x=1;x<World.SIZE-1;x++)for(int y=1;y<World.SIZE-1;y++)
                check(map.worldStructureAt(x+.5,y+.5,.20),
                    "city parcel incorrectly buildable at "+x+","+y+" seed "+seed);
            for(CityLayout.Plot lot:map.plots())
                if(lot.template().category()==CityLayout.Category.OPEN&&
                   lot.template().variant()==2){
                    double cx=(lot.x()+lot.right())*CityLayout.CELL/2.0;
                    double cy=(lot.y()+lot.bottom())*CityLayout.CELL/2.0;
                    check(map.worldStructureAt(cx,cy,1.5),
                        "empty lot cannot be player construction land");
                }
            check(allFloorsConnected(map),"disconnected walkable area");
            roadsConnected(map);
            for(int i=0;i<World.SIZE;i++){
                check(map.tile(i,0)==1&&map.tile(0,i)==1,"map border not closed");
                check(map.tile(i,World.SIZE-1)==1&&map.tile(World.SIZE-1,i)==1,"map border not closed");
            }
            maps.add(map.roadTiles().toString());
            System.out.println("PASS plot seed "+seed+": "+map.roadTiles().size()+" road tiles, "+map.plots().size()+" plots, "+standard+" standard lots");
        }
        check(maps.size()>=5,"road layouts insufficiently varied");
        for (long seed : seeds) {
            testStreetFrontage(seed);
            testApproachesStayClear(seed);
        }
        for (long seed = -32; seed < 32; seed++) testStreetFrontage(seed);
        CityLayout firstFrontage = CityLayout.generate(20261020L, CityLayout.Version.FRONTAGE);
        CityLayout secondFrontage = CityLayout.generate(20261020L, CityLayout.Version.FRONTAGE);
        check(firstFrontage.plots().equals(secondFrontage.plots()), "Frontage plots not deterministic");
        check(firstFrontage.roadTiles().equals(secondFrontage.roadTiles()), "Frontage roads not deterministic");
        for (CityLayout.Plot plot : firstFrontage.plots())
            check(firstFrontage.entrances(plot).equals(secondFrontage.entrances(plot)),
                "Frontage door choices not deterministic");
        System.out.println("PASS STREET FRONTAGE: 72 runs; closed shells and clear street-to-room approaches");
        System.out.println("PASS CITY LAYOUT: "+CityLayout.templateCount()+" variants; seeded tiling, graph, and connectivity");
    }
}
