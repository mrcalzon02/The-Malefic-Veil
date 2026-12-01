package veil.gpu;

import veil.*;

/** Actual seed/GLB rooftop and ground shelter regression in desktop GPU CI. */
public final class GpuRoofExposureTest {
    private static void check(boolean ok,String why){
        if(!ok)throw new AssertionError(why);
    }
    private record Bay(double x,double z) {}
    private static void checkRoofStacks(CityLayout.Version version)throws Exception{
        World world=new World(20261020L,version);
        UrbanScene scene=new UrbanScene(world);
        GpuRoofExposure cover=new GpuRoofExposure(scene);
        check(cover.roofCount()>0,"Real generated source rooftops absent");
        var roof=cover.pointNear(66,66);
        check(cover.covered(roof.x(),roof.y()-1,roof.z()),
            "Upward geometric ray missed source roof triangle");
        check(!cover.covered(roof.x(),roof.y()+60,roof.z()),
            "Above-roof surface incorrectly sheltered");

        var heights=new java.util.HashMap<Bay,Double>();
        for(var instance:scene.instances())if(UrbanScene.isRoof(instance)){
            var mesh=scene.models().get(instance.model());
            double top=instance.heightOffset()+instance.scale()*mesh.bounds()[4];
            heights.merge(new Bay(instance.x(),instance.y()),top,Math::max);
        }
        int indoors=0,outdoors=0,tops=0,stacked=0;
        for(var instance:scene.instances()){
            var mesh=scene.models().get(instance.model());
            if(instance.model().matches("city-roof-[ab]")){
                double top=instance.heightOffset()+instance.scale()*mesh.bounds()[4];
                boolean belowUpper=heights.get(new Bay(instance.x(),instance.y()))-top>.08;
                check(cover.exposure(instance,mesh)==(belowUpper?0f:1f),
                    "A roof deck should be sheltered exactly when covered by another storey");
                check(cover.covered(instance.x(),instance.heightOffset()-.25,instance.y()),
                    "A roof deck failed to shelter its own bay");
                if(belowUpper)stacked++;
                else tops++;
            }
            if(!instance.model().startsWith("road-"))continue;
            float exposure=cover.exposure(instance,mesh);
            if(exposure==0)indoors++;
            else if(exposure==1)outdoors++;
            else throw new AssertionError("Exposure must be 0 or 1");
        }
        check(indoors>0&&outdoors>0&&tops>0&&stacked>0,
            "Missing real sheltered/exposed source-ground pair "+indoors+"/"+outdoors);
        System.out.println("PASS GPU_ROOF_GEOMETRY_SOURCE "+version+" roofs="+cover.roofCount()+
            " shelteredGround="+indoors+" openGround="+outdoors+" exposedRoofs="+tops+" stacked="+stacked);
    }
    public static void main(String[] args)throws Exception{
        for(var version:CityLayout.Version.values())checkRoofStacks(version);
    }
}
