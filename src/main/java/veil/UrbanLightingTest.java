package veil;

import java.util.*;

/** Verify that light sources are real Kenney fixtures, never invented emissive cubes. */
public final class UrbanLightingTest {
    private static void check(boolean yes,String why){if(!yes)throw new AssertionError(why);}
    public static void main(String[] args)throws Exception{
        for(var version:CityLayout.Version.values())
            verify(new World(20261020L,version));
    }

    private static void verify(World world)throws Exception{
        var scene=new UrbanScene(world);
        UrbanLighting lighting=scene.lighting();
        check(lighting.lights().size()>12,"Insufficient real streetlight coverage");
        int placed=0,headIndex=0,streetPosts=0;
        for(World.UrbanProp prop:world.urbanProps){
            if(!prop.model().startsWith("detail-light-"))continue;
            placed++;
            float[] source=GlbMesh.asset(prop.model()).bounds();
            double height=(source[4]-source[1])*prop.scale();
            boolean traffic=prop.model().equals("detail-light-traffic");
            boolean doubleArm=prop.model().equals("detail-light-double");
            if(traffic){
                check(height>4.9&&height<5.1,"Traffic signal lost its vehicle clearance");
            }else if(height>5){
                check(height<5.4,"Street lamp exceeds its designed height");
                streetPosts++;
                if(!prop.solid())checkStreetCurb(world,prop,doubleArm);
            }else{
                check(height>3.55&&height<3.75,"Courtyard lamp is out of scale");
                check(world.cityTraversal.roomAt(0,prop.x(),prop.y())==null,
                    "Courtyard lamp penetrates a roofed room");
            }
            int count=doubleArm?2:1;
            double totalIntensity=0;
            for(int i=0;i<count;i++){
                check(headIndex<lighting.lights().size(),"Missing fixture head");
                var light=lighting.lights().get(headIndex++);
                check(light.meshId().equals(prop.model()),"Ghost light with no fixture");
                check(light.radius()>4&&light.radius()<20&&light.intensity()>0,
                    "Invalid light falloff");
                totalIntensity+=light.intensity();
                double dx=(light.x()-prop.x())/prop.scale(),dz=(light.z()-prop.y())/prop.scale();
                double cos=Math.cos(prop.heading()),sin=Math.sin(prop.heading());
                double x=dx*cos+dz*sin,z=-dx*sin+dz*cos;
                double y=(light.y()-prop.heightOffset())/prop.scale();
                check(x>=source[0]&&x<=source[3]&&z>=source[2]&&z<=source[5],
                    "Light missed the source fixture horizontally");
                check(y>source[4]-.16&&y<source[4],"Light above the source fixture or in the stem");
                if(traffic)check(z<-.38&&z>-.50,"Traffic light missed the signal housing");
                else check(i==0?z<-.13&&z>-.20:z>.13&&z<.20,
                    "Street light missed an arm");
            }
            check(Math.abs(totalIntensity-1)<1e-6,"Double fixture changed total brightness");
        }
        var interior=lighting.lights().subList(headIndex,lighting.lights().size());
        check(interior.size()==lighting.roomFixtures().size()&&interior.size()>20,
            "Ceiling emitters and real room fixtures disagree");
        var bulb=scene.models().get(UrbanLighting.ROOM_FIXTURE);
        check(bulb!=null&&bulb.surfaces().stream().anyMatch(face->
            UrbanLighting.lensType(UrbanLighting.ROOM_FIXTURE,face.triangle())==2),
            "Approved bulb geometry or its glass did not load");
        var stock=scene.models().get("detail-light-single");
        check(stock.surfaces().stream().anyMatch(face->
            UrbanLighting.lensType("detail-light-single",face.triangle())==1),
            "Stock streetlamp lens did not resolve");
        var visible=new HashSet<>(scene.instances());
        boolean litUpper=false;
        for(int i=0;i<interior.size();i++){
            var light=interior.get(i);
            var fixture=lighting.roomFixtures().get(i);
            var room=light.room();
            check(visible.contains(fixture)&&fixture.model().equals(light.meshId())&&
                light.x()==fixture.x()&&light.z()==fixture.y()&&fixture.heightOffset()==room.ceiling(),
                "Interior emitter lost the mounted scene fixture");
            check(light.y()>fixture.heightOffset()+bulb.bounds()[1]&&
                light.y()<fixture.heightOffset()-.469,"Emitter missed the bulb glass");
            check(light.reachesRoom(light.x(),room.elevation(),light.z())&&
                !light.reachesRoom(light.x(),room.elevation()-.36,light.z())&&
                !light.reachesRoom(room.maxX()+.1,light.y(),light.z()),
                "Room light escaped its floor or exterior walls");
            for(var stair:world.cityTraversal.stairs(room.plot()))
                check(stair.lowerLevel()!=room.level()||
                    !stair.openingContains(light.x(),light.z(),.25),"Fixture mounted over stair opening");
            if(room.level()>0){
                litUpper=true;
                check(lighting.nearby(light.x(),room.elevation()+1.65,light.z(),8).contains(light),
                    "Ceiling light was excluded from its own floor's render budget");
            }
        }
        check(litUpper,"No upper room fixture");

        check(streetPosts>12,"Too few full-size street fixtures");
        for(int x=1;x<World.SIZE;x+=7)for(int y=1;y<World.SIZE;y+=7){
            var near=lighting.nearby(x,y,8);
            check(near.size()<=8,"GPU light budget overflow");
            for(int i=1;i<near.size();i++){
                var a=near.get(i-1);var b=near.get(i);
                double da=Math.hypot(a.x()-x,a.z()-y);
                double db=Math.hypot(b.x()-x,b.z()-y);
                check(da<=db+.000001,"Lights not nearest-first");
            }
            check(near.equals(lighting.nearby(x,y,8)),"Nonrepeatable light selection");
        }
        check(lighting.nearby(1,1,0).isEmpty(),"Zero light budget ignored");
        try{lighting.nearby(1,1,100);throw new AssertionError("Unbounded lights");}
        catch(IllegalArgumentException expected){}
        System.out.println("PASS UrbanLightingTest "+world.city.version()+": "+placed+
            " Kenney fixtures, "+streetPosts+" full-size street posts, "+headIndex+
            " aligned lamp heads, and "+interior.size()+" mounted room fixtures");
    }

    private static void checkStreetCurb(World world,World.UrbanProp prop,boolean doubleArm){
        int cell=CityLayout.CELL;
        int x=(int)prop.x()/cell,z=(int)prop.y()/cell;
        var road=world.city.roadTiles().stream().filter(tile->tile.x()==x&&tile.y()==z)
            .findFirst().orElseThrow(()->new AssertionError("Street lamp missed the road"));
        double u=prop.x()-x*cell,v=prop.y()-z*cell;
        int side=v==.5?0:u==cell-.5?1:v==cell-.5?2:u==.5?3:-1;
        check(side>=0&&(road.connections()&(1<<side))==0,"Street post blocks a connected road edge");
        double yaw=((side+(doubleArm?1:2))&3)*Math.PI/2;
        check(Math.abs(yaw-prop.heading())<1e-6,"Street arm crosses the wrong road edge");
    }
}