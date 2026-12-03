package veil;

import java.util.*;

/**
 * Assemble the CITY ITSELF from the licensed Kenney Retro Urban Kit's tile grammar.
 * The 6x6 CityLayout cell is a macroplot unit: actual roadway pieces, pavement,
 * floors, walls, doors and roofs are instantiated from source GLB modules.
 * The authoritative CityLayout tile map remains the collider/LOS source.
 */
public final class UrbanTileAssembler {
    private UrbanTileAssembler(){}
    private static final int CELL=CityLayout.CELL;
    // Kenney road lamps are .96 m and the traffic signal is 1.04 m at unit scale.
    private static final double STREET_LIGHT_SCALE=5.5;
    private static final double COURTYARD_LIGHT_SCALE=3.8;
    private static final double TRAFFIC_SIGNAL_SCALE=4.8;
    private static void add(List<World.UrbanProp> out,String id,double x,double y,
                            double rotation,double scale,double radius){
        out.add(new World.UrbanProp(id,x,y,rotation,scale,radius));
    }
    private static long roll(long seed,int x,int y,int salt){
        return World.mix(seed ^ ((long)x*0x9e3779b97f4a7c15L) ^
            ((long)y*0x632be59bd9b4e019L) ^ ((long)salt*0x1234f017L));
    }
    private static String from(long n,String... ids){
        return ids[(int)Math.floorMod(n,ids.length)];
    }
    public static List<World.UrbanProp> assemble(long seed,CityLayout city,double[][] spawns){
        return assemble(seed,city,spawns,new CityTraversal(city));
    }
    static List<World.UrbanProp> assemble(long seed,CityLayout city,double[][] spawns,
                                        CityTraversal traversal){
        Objects.requireNonNull(city);
        List<World.UrbanProp> assembled=new ArrayList<>();
        // The connected road graph is represented by the actual asphalt LEGO tiles,
        // not by paintings scattered arbitrarily over independent geometry.
        for(CityLayout.Road road:city.roadTiles()){
            int x=road.x(),y=road.y(),bits=road.connections();
            // Every world tile has exactly one licensed Kenney road surface.
            // Pavement is placed on *external* edges, never across connected
            // road exits: route continuity is derived from the road graph.
            for(int sx=0;sx<CELL;sx++)for(int sy=0;sy<CELL;sy++){
                int tx=x*CELL+sx,ty=y*CELL+sy;
                boolean outerWest=sx==0&&(bits&8)==0;
                boolean outerEast=sx==CELL-1&&(bits&2)==0;
                boolean outerNorth=sy==0&&(bits&1)==0;
                boolean outerSouth=sy==CELL-1&&(bits&4)==0;
                boolean curb=outerWest||outerEast||outerNorth||outerSouth;
                long n=roll(seed,tx,ty,44);
                String ground=curb?"road-asphalt-pavement":
                    (n&31)==0?"road-asphalt-damaged":"road-asphalt-center";
                add(assembled,ground,tx+.5,ty+.5,0,1,0);
            }
            // Lit crossings are actual source fixtures along the sidewalk,
            // never invented emissive cubes. Fixtures are visual while the
            // original road/plot map remains the sole collision authority.
            long street=roll(seed,x,y,238);
            if((street&3)==0)placeStreetLamp(assembled,road,street,spawns);
            if(Integer.bitCount(bits)>=3&&(street&7)==5){
                double ax=x*CELL+.5,ay=y*CELL+CELL-1.5;
                if(clearSpawns(ax,ay,spawns,4))
                    add(assembled,"detail-barrier-type-a",ax,ay,Math.PI/2,0.9,0);
            }
        }
        for(CityLayout.Plot plot:city.plots()){
            CityLayout.Category category=plot.template().category();
            int variant=plot.template().variant();
            boolean vacant=category==CityLayout.Category.OPEN&&variant==2;
            for(int mx=plot.x();mx<plot.right();mx++)
                for(int my=plot.y();my<plot.bottom();my++){
                    for(int sx=0;sx<CELL;sx++)for(int sy=0;sy<CELL;sy++){
                        int tx=mx*CELL+sx,ty=my*CELL+sy;
                        long n=roll(seed,tx,ty,91);
                        // Plot archetypes own their surface palette: the whole
                        // block reads as a court, park, yard or building lot.
                        // Rare scars interrupt that base; never random checkerboard.
                        String ground=switch(category){
                            case HAZARD -> (n&31)==0?"road-dirt-damaged":"road-dirt-center";
                            case RESOURCE -> (variant==3||variant==4||variant==7)
                                ?"road-asphalt-pavement":"road-dirt-center";
                            case SAFE -> (n&63)==0?"road-asphalt-damaged":"road-asphalt-pavement";
                            case OPEN -> switch(variant){
                                case 0,1,4,6 -> "road-asphalt-pavement";
                                case 3,7 -> "grass";
                                case 2,5 -> (n&15)==0?"grass":"road-dirt-center";
                                default -> "grass";
                            };
                        };
                        add(assembled,ground,tx+.5,ty+.5,0,1,0);
                    }
                }
            CityStructures.place(city, plot, traversal, assembled);
            // Lot dressing respects the existing authored plot categorization, rather
            // than randomly scattering contradictory geometry across city roads.
            double ix=(plot.x()+plot.right())*CELL/2.0,
                iy=(plot.y()+plot.bottom())*CELL/2.0;
            long n=roll(seed,plot.x(),plot.y(),187);
            String detail=switch(category){
                case HAZARD -> from(n,"scaffolding-structure","detail-bricks-type-a",
                    "detail-bricks-type-b","wall-broken-type-a","detail-cables-type-a",
                    "detail-barrier-strong-damaged","planks");
                case RESOURCE -> from(n,"pallet","pallet-small","truck-flat",
                    "detail-dumpster-closed","detail-dumpster-open",
                    "scaffolding-floor","detail-beam","planks");
                case SAFE -> from(n,"detail-bench","detail-light-single",
                    "detail-light-double","detail-awning-small",
                    "detail-awning-wide","wall-steps-type-a","detail-barrier-type-a");
                case OPEN -> from(n,"tree-small","tree-pine-small","tree-shrub",
                    "tree-large","tree-park-large","detail-bench",
                    "detail-light-traffic");
            };
            // No new obstruction without an agreed game collider: authoring the
            // visual kit is separate from changing legal movement and spawn routes.
            // Dressed plots get a small reproducible composition, not just
            // one prop in the middle of an otherwise empty 12x12 parcel.
            int area=(plot.right()-plot.x())*(plot.bottom()-plot.y());
            int desired=Math.max(1,Math.min(5,area+1));
            int minX=plot.x()*CELL+1,maxX=plot.right()*CELL-2;
            int minY=plot.y()*CELL+1,maxY=plot.bottom()*CELL-2;
            for(int piece=0;piece<desired&&!vacant;piece++){
                long local=roll(seed,plot.x(),plot.y(),187+piece*19);
                int dx=Math.max(1,maxX-minX+1),dy=Math.max(1,maxY-minY+1);
                double ox=minX+Math.floorMod(local,dx)+.5;
                double oy=minY+Math.floorMod(local>>>17,dy)+.5;
                if(city.tile((int)ox,(int)oy)!=0||!clearSpawns(ox,oy,spawns,3.0))continue;
                if(city.intersectsEntryApproach(plot,ox,oy,1.4))continue;
                if(traversal.stairs(plot).stream().anyMatch(stair -> stair.lowerLevel()==0 &&
                    stair.clearanceContains(ox,oy,.5)))continue;
                String model=piece==0?detail:switch(category){
                    case HAZARD -> from(local,"detail-bricks-type-a","planks",
                        "detail-cables-type-b","detail-barrier-strong-damaged");
                    case RESOURCE -> from(local,"pallet","pallet-small",
                        "detail-beam","detail-dumpster-closed","scaffolding-poles");
                    case SAFE -> from(local,"detail-bench","detail-light-single",
                        "detail-barrier-type-b","detail-awning-small");
                    case OPEN -> from(local,"tree-small","tree-shrub",
                        "detail-bench","tree-pine-small");
                };
                // Roofed rooms have their own ceiling fixtures. The tall courtyard lamp
                // crosses the deck of a shop when it is scattered on its interior floor.
                if(model.startsWith("detail-light-") && traversal.roomAt(0,ox,oy)!=null)continue;
                double scale=model.equals("detail-light-traffic")?TRAFFIC_SIGNAL_SCALE:
                    model.startsWith("detail-light-")?COURTYARD_LIGHT_SCALE:
                    model.contains("tree")?2.1:
                    model.contains("truck")?1.5:
                    model.contains("detail-bench")?3.2:
                    model.contains("dumpster")?2.4:
                    model.contains("barrier")?2.2:
                    model.contains("scaffolding")?2.0:1.6;
                add(assembled,model,ox,oy,(local&3)*Math.PI/2,scale,0);
            }
        }
        // Distinct source-backed obstacles remain physical and co-located;
        // increase their visuals to adult-height street furniture.
        add(assembled,"detail-barrier-type-a",5.2,1.5,0,2.4,.60);
        add(assembled,"detail-bench",4.3,2.5,0,3.2,.74);
        add(assembled,"detail-dumpster-closed",9.1,2.2,0,2.4,.78);
        add(assembled,"detail-light-single",7.8,2.2,0,STREET_LIGHT_SCALE,.20);
        return List.copyOf(assembled);
    }
    private static void placeStreetLamp(List<World.UrbanProp> result,CityLayout.Road road,
                                        long selection,double[][] spawns){
        int preferred=(int)(selection>>>6)&3;
        int along=1+(int)((selection>>>8)%(CELL-2));
        boolean doubleArm=(selection&32)!=0;
        for(int i=0;i<4;i++){
            int side=(preferred+i)&3;
            if((road.connections()&(1<<side))!=0)continue;
            double x=road.x()*CELL+(side==1?CELL-.5:side==3?.5:along+.5);
            double y=road.y()*CELL+(side==2?CELL-.5:side==0?.5:along+.5);
            if(!clearSpawns(x,y,spawns,4))continue;
            // The stock single arm points along local -Z. Double arms run along
            // the curb so the outward head clears storefront walls above it.
            int yaw=(side+(doubleArm?1:2))&3;
            add(result,doubleArm?"detail-light-double":"detail-light-single",
                x,y,yaw*Math.PI/2,STREET_LIGHT_SCALE,0);
            return;
        }
    }
    private static boolean clearSpawns(double x,double y,double[][] spawns,double range){
        for(double[] point:spawns)if(Math.hypot(x-point[0],y-point[1])<range)return false;
        return true;
    }
}
