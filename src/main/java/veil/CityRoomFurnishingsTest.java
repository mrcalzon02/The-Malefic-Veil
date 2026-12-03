package veil;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Source-backed furniture must read as occupied rooms without changing walkable city authority. */
public final class CityRoomFurnishingsTest {
    private static final long REFERENCE_SEED=20261020L;
    private static final double STEP=.125;
    private static final String ACCOUNT="acct_"+"e".repeat(64);
    private static final double[] CARDINAL={0,1,0,-1,0};

    private record Point(double x,double z) {}

    private record Footprint(World.UrbanProp prop,CityTraversal.Room room,double minX,
                             double minZ,double maxX,double maxZ) {
        boolean blocks(double x,double z,double padding) {
            double dx=Math.max(0,Math.max(minX-x,x-maxX)), dz=Math.max(0,Math.max(minZ-z,z-maxZ));
            return Math.hypot(dx,dz)<=padding;
        }
    }

    public static void main(String[] args) throws Exception {
        int total=0;
        var rooms=new HashSet<String>();
        var models=new HashSet<String>();
        for (int i=0;i<20;i++) {
            long seed=i==0?REFERENCE_SEED:i-1;
            var world=new World(seed,CityLayout.Version.FRONTAGE);
            var placements=world.roomFurnishings();
            check(!placements.isEmpty() &&
                placements.equals(new World(seed,CityLayout.Version.FRONTAGE).roomFurnishings()),
                "Unfurnished or nondeterministic City A seed "+seed);
            var footprints=verifyScene(world);
            for (var shape:footprints) {
                var room=shape.room;
                rooms.add(family(room.plot())+"/"+room.level());
                models.add(shape.prop.model());
            }
            total+=placements.size();
            if (seed==REFERENCE_SEED) verifyReference(world,footprints);
        }
        check(rooms.containsAll(Set.of("civic/0","civic/1","industrial/0","industrial/1")) &&
            models.size()>=5,"The populated rooms did not cover both floor levels and furniture families");
        System.out.printf("PASS CITY_ROOM_FURNISHINGS seeds=20 placements=%d models=%d both families and floors, valid routes, cold player/truck positions%n",
            total,models.size());
    }

    private static List<Footprint> verifyScene(World world) throws IOException {
        var scene=new UrbanScene(world);
        var rendered=new HashSet<>(scene.instances());
        var result=new ArrayList<Footprint>();
        var seeded=new HashSet<>(world.urbanProps);
        check(scene.batches().instanceCount()==scene.instances().size(),
            "The populated district dropped placements from the render batches");
        for (var prop:world.roomFurnishings()) {
            var mesh=scene.models().get(prop.model());
            check(!prop.solid() && !seeded.contains(prop) && mesh!=null && mesh.triangleCount()>0
                && mesh.surfaces().stream().anyMatch(face->face.texture()!=null)
                && rendered.contains(new UrbanScene.ModelInstance(prop.model(),prop.x(),prop.y(),prop.heading(),
                    prop.scale(),1,prop.heightOffset())), "Room furniture did not resolve to rendered, non-solid source geometry");
            if (CityFurniturePack.contains(prop.model())) {
                check(prop.scale()==1 && CityFurniturePack.model(prop.model())==mesh,
                    "The furniture did not retain its exact pinned native mesh and scale");
            }
            float[] bounds=mesh.bounds();
            double bottom=prop.heightOffset()+bounds[1]*prop.scale();
            int level=(int)Math.round(bottom/CityLayout.SECTION);
            var room=world.cityTraversal.roomAt(level,prop.x(),prop.y());
            check(room!=null && family(room.plot())!=null && Math.abs(bottom-room.elevation())<.001
                && prop.heightOffset()+bounds[4]*prop.scale()<room.ceiling(),
                "Furniture did not sit on the floor of an eligible room: "+prop);

            var shape=footprint(prop,room,bounds);
            check(room.contains(shape.minX,shape.minZ,0) && room.contains(shape.maxX,shape.maxZ,0),
                "Furniture mesh footprint extends outside its intended room: "+prop);
            verifyClearances(world,shape);
            result.add(shape);
        }
        return result;
    }

    private static String family(CityLayout.Plot plot) {
        String template=plot.template().id();
        if (template.endsWith("barricaded-shop") || template.endsWith("abandoned-market")
                || template.endsWith("field-pharmacy")) return "civic";
        if (template.endsWith("supply-depot") || template.endsWith("workshop")
                || template.endsWith("freight-terminal")) return "industrial";
        return null;
    }

    private static Footprint footprint(World.UrbanProp prop,CityTraversal.Room room,float[] bounds) {
        double minX=Double.POSITIVE_INFINITY,minZ=Double.POSITIVE_INFINITY;
        double maxX=Double.NEGATIVE_INFINITY,maxZ=Double.NEGATIVE_INFINITY;
        double cos=Math.cos(prop.heading()), sin=Math.sin(prop.heading());
        for (float sourceX:new float[]{bounds[0],bounds[3]}) for (float sourceZ:new float[]{bounds[2],bounds[5]}) {
            double x=prop.x()+prop.scale()*(sourceX*cos-sourceZ*sin);
            double z=prop.y()+prop.scale()*(sourceX*sin+sourceZ*cos);
            minX=Math.min(minX,x); maxX=Math.max(maxX,x);
            minZ=Math.min(minZ,z); maxZ=Math.max(maxZ,z);
        }
        return new Footprint(prop,room,minX,minZ,maxX,maxZ);
    }

    private static void verifyClearances(World world,Footprint shape) {
        var room=shape.room;
        var stairs=world.cityTraversal.stairs(room.plot());
        int level=room.level();
        for (int i=0;i<=4;i++) for (int j=0;j<=4;j++) {
            double x=shape.minX+(shape.maxX-shape.minX)*i/4;
            double z=shape.minZ+(shape.maxZ-shape.minZ)*j/4;
            if (level==0)
                check(world.tile((int)Math.floor(x),(int)Math.floor(z))==0 &&
                    !world.city.intersectsEntryApproach(room.plot(),x,z,0),"Furniture occupied an entrance or wall");
            else
                check(world.cityTraversal.roomAt(level,x,z)==room,"Furniture crossed an upper room edge");
            for (var stair:stairs) if (level==stair.lowerLevel()||level==stair.lowerLevel()+1)
                check(!stair.clearanceContains(x,z,.02),"Furniture intrudes on a stair or landing");
        }
        for (var pickup:world.pickups) if (pickup.level==level)
            check(!shape.blocks(pickup.x,pickup.y,.18),"Furniture occupied the approach to an existing pickup");
    }

    private static void verifyReference(World world,List<Footprint> footprints) throws Exception {
        var host=new ArenaSystems(world,false);
        var player=host.join(1);
        check(host.assignAccount(player.id,ACCOUNT),"Cannot establish saved furniture test account");
        for (var key:List.of(CityParcelFit.SHOP,CityParcelFit.WAREHOUSE)) {
            var plot=CityParcelFitTest.plot(world,key);
            var lower=world.cityTraversal.rooms(plot).get(0);
            var upper=world.cityTraversal.rooms(plot).get(1);
            check(footprints.stream().filter(item->item.room.equals(lower)).count()>=2 &&
                footprints.stream().filter(item->item.room.equals(upper)).count()>=2,
                "A reference building did not retain several furnishings upstairs and downstairs");

            var stair=world.cityTraversal.stairs(plot).get(0);
            var door=world.city.entrances(plot).stream().filter(CityLayout.Entrance::roadFacing).findFirst().orElseThrow();
            int side=door.side().ordinal();
            var outside=new Point(door.x()+CARDINAL[side]*.75,door.y()-CARDINAL[side+1]*.75);
            var foot=new Point(stair.worldX(-.375,0),stair.worldY(-.375,0));
            var ground=route(world,lower,footprints,outside,foot);
            player.x=outside.x; player.y=outside.z; player.resetWalkingPose();
            for (var point:ground) move(host,player,point);
            double top=stair.run()+.325;
            int steps=(int)Math.ceil((top+.375)/STEP);
            for (int i=1;i<=steps;i++) {
                double distance=-.375+(top+.375)*i/steps;
                move(host,player,new Point(stair.worldX(distance,0),stair.worldY(distance,0)));
            }
            check(player.walkingPose().level()==1 && player.walkingPose().stair()<0,
                "Actual host route did not reach a furnished upper floor");

            int slot=World.ORIGINAL_PICKUP_COUNT+(key.equals(CityParcelFit.SHOP)?0:1);
            var pickup=world.pickups.get(slot);
            var upperPath=route(world,upper,footprints,new Point(player.x,player.y),
                new Point(Math.rint(pickup.x/STEP)*STEP,Math.rint(pickup.y/STEP)*STEP));
            for (var point:upperPath) move(host,player,point);
            check(pickup.reachableFrom(player.walkingPose()),"Upstairs room lost its real pickup approach");
        }
        verifySavedProjection(host,player,footprints);
    }

    private static List<Point> route(World world,CityTraversal.Room room,List<Footprint> shapes,
            Point start,Point finish) {
        var obstacles=shapes.stream().filter(shape->shape.room.equals(room)).toList();
        double x0=room.minX()-1,z0=room.minY()-1;
        int cols=(int)((room.maxX()-x0+1)/STEP)+1;
        int rows=(int)((room.maxY()-z0+1)/STEP)+1;
        int begin=index(start,x0,z0,cols), end=index(finish,x0,z0,cols);
        int[] last=new int[cols*rows], queue=new int[last.length];
        Arrays.fill(last,-1);
        check(clear(world,room,obstacles,start)&&clear(world,room,obstacles,finish),
            "A furnished aisle lost an entrance, landing or pickup endpoint");
        last[begin]=begin;
        queue[0]=begin;
        for (int read=0,write=1; read<write && last[end]<0; read++) {
            int current=queue[read], ix=current%cols, iz=current/cols;
            var from=new CityTraversal.Pose(x0+ix*STEP,z0+iz*STEP,room.elevation(),room.level(),-1);
            for (int i=0;i<4;i++) {
                int tx=ix+(int)CARDINAL[i], tz=iz+(int)CARDINAL[i+1];
                if (tx<0||tz<0||tx>=cols||tz>=rows) continue;
                int cell=tz*cols+tx;
                if (last[cell]>=0) continue;
                var next=new Point(x0+tx*STEP,z0+tz*STEP);
                var pose=world.cityTraversal.step(from,next.x,next.z);
                if (pose==null||pose.stair()>=0||pose.level()!=room.level()||!clear(world,room,obstacles,next))
                    continue;
                last[cell]=current;
                queue[write++]=cell;
            }
        }
        check(last[end]>=0,"There is no player-width aisle in the furnished room "+room);
        var traverse=new ArrayList<Point>();
        for (int cell=end;cell!=begin;cell=last[cell])
            traverse.add(new Point(x0+(cell%cols)*STEP,z0+(cell/cols)*STEP));
        Collections.reverse(traverse);
        return traverse;
    }

    private static int index(Point p,double x,double z,int cols) {
        return (int)Math.round((p.z-z)/STEP)*cols+(int)Math.round((p.x-x)/STEP);
    }

    private static boolean clear(World world,CityTraversal.Room room,List<Footprint> shapes,Point p) {
        return (room.level()==0?world.canWalk(p.x,p.z):world.cityTraversal.supports(room.level(),p.x,p.z))
            && shapes.stream().noneMatch(shape->shape.blocks(p.x,p.z,CityTraversal.BODY_RADIUS));
    }

    private static void move(ArenaSystems host,ArenaSystems.Player p,Point next) {
        check(host.move(p.id,next.x,next.z,0,0),"Host rejected the measured furnished aisle step "+next);
    }

    private static void verifySavedProjection(ArenaSystems host,ArenaSystems.Player p,List<Footprint> shapes)
            throws IOException {
        var upper=shapes.stream().filter(shape->shape.room.level()==1
            && host.world.canWalk(shape.prop.x()+.125,shape.prop.y()) && host.world.canWalk(shape.prop.x(),shape.prop.y()))
            .findFirst().orElseThrow();
        p.x=upper.prop.x()+.125; p.y=upper.prop.y(); p.resetWalkingPose();
        move(host,p,new Point(upper.prop.x(),upper.prop.y()));
        check(p.onGround(),"Upper furniture projected collision onto the ground");
        check(host.vehicles.restore(0,121.5,34.5,Math.PI/2,80,200),"Furniture blocked existing freight parking");
        var path=Files.createTempDirectory("veil-furnished-realm-");
        try {
            HostCheckpoint.save(host,path);
            var cold=new ArenaSystems(new World(REFERENCE_SEED,CityLayout.Version.FRONTAGE),false);
            check(HostCheckpoint.load(cold,path),"Furnished realm could not cold-load");
            var resumed=cold.join(1);
            check(cold.assignAccount(resumed.id,ACCOUNT) && resumed.walkingPose().equals(p.walkingPose()),
                "Furnishing projected a collider onto a previously accepted save position");
            var car=cold.vehicles.state(0);
            check(car.x()==121.5 && car.y()==34.5 && car.fuel()==80,"Furniture lost an accepted truck checkpoint");
        } finally {
            try(var files=Files.walk(path)) {
                for (Path entry:files.sorted(Comparator.reverseOrder()).toList()) Files.delete(entry);
            }
        }
    }

    private static void check(boolean valid,String reason) {
        if (!valid) throw new AssertionError(reason);
    }
}
