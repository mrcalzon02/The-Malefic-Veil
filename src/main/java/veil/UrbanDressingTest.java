package veil;

import java.util.*;

/** End-to-end source & physics checks for city vegetation and derelict vehicles. */
public final class UrbanDressingTest {
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    public static void main(String[] args)throws Exception{
        int totalLoads=0;
        for(long seed:new long[]{20261020L,11L,93L}){
            World world=new World(seed);
            var dressing=UrbanDressing.generate(seed,world.city,world.spawns);
            check(dressing.equals(UrbanDressing.generate(seed,world.city,world.spawns)),
                "Seeded scenery must be stable");
            check(world.urbanProps.containsAll(dressing),"Scenery missing from authoritative world");
            int trees=0,trucks=0,cars=0,loads=0;
            var scene=new UrbanScene(world);
            var ggbot=GGBotCarPack.available()?GGBotCarPack.required().names():java.util.Set.<String>of();
            var library=KenneyAssetPack.load().modelNames();
            for(World.UrbanProp p:dressing){
                check(library.contains(p.model()+".glb")||ggbot.contains(p.model()),
                    "Unlicensed/missing source "+p.model());
                check(p.solid()&&p.radius()>0,"Visible trunk/hulk lacks authoritative collision");
                check(world.city.tile((int)p.x(),(int)p.y())==0,"Blocked cell receives foliage or vehicle");
                for(double[] spawn:world.spawns)
                    check(Math.hypot(p.x()-spawn[0],p.y()-spawn[1])>=5,
                        "City spawn obstructed");
                if(p.model().startsWith("tree-"))trees++;
                if(p.model().startsWith("truck-")){
                    trucks++;
                    if(p.model().endsWith("-cargo")){
                        checkMountedLoad(scene,p);
                        loads++;
                    }
                }
                if(p.model().startsWith("ggbot-"))cars++;
            }
            check(trees>=3,"No city tree canopy");
            check(trucks>=2,"No parked Kenney trucks");
            if(!ggbot.isEmpty())check(cars>=1,"No GGBot civilian/wreck cars");
            check(world.canWalk(world.spawns[0][0],world.spawns[0][1]),
                "Player starting position lost");
            totalLoads+=loads;
            System.out.println("PASS UrbanDressingTest seed="+seed+" trees="+trees+
                " kenneyTrucks="+trucks+" mountedLoads="+loads+" ggbotCars="+cars);
        }
        check(totalLoads>0,"No loaded parked truck was exercised");
    }

    private static void checkMountedLoad(UrbanScene scene,World.UrbanProp parked){
        String bodyId=parked.model().substring(0,parked.model().length()-"-cargo".length());
        var nearby=scene.nearby(parked.x(),parked.y(),.5);
        check(nearby.contains(new UrbanScene.ModelInstance(bodyId,parked.x(),parked.y(),
            parked.heading(),parked.scale(),1,parked.heightOffset())),
            "Loaded parked vehicle lost its cab, wheels or frame");
        var cargo=nearby.stream().filter(prop->prop.model().equals(parked.model())).findFirst()
            .orElseThrow(()->new AssertionError("Cargo missing from parked truck"));
        check(cargo.heading()==parked.heading()&&cargo.heightOffset()>.25,
            "Parked cargo is still standing on the street");
        double dx=cargo.x()-parked.x(),dy=cargo.y()-parked.y();
        double scale=parked.scale();
        double back=(-Math.sin(parked.heading())*dx+Math.cos(parked.heading())*dy)/scale;
        check(back>.20&&back<.26,"Cargo is centered on the cab or outside the bed");
        float[] box=scene.models().get(cargo.model()).bounds();
        float[] chassis=scene.models().get(bodyId).bounds();
        double rear=back+box[5]*cargo.scale()/scale;
        double front=back+box[2]*cargo.scale()/scale;
        check(front>-.36&&rear<chassis[5]+.01,
            "Cargo overhang exceeds the stock truck bed");
        check(Math.abs(chassis[2]*scale)<parked.radius()+.05,
            "Parked chassis no longer fits its calibrated longitudinal footprint");
    }
}
