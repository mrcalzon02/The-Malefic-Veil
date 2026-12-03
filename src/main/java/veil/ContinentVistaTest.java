package veil;

import java.util.*;

/** Continental mesh must use actual seed, tile geometry, and bounded visibility. */
public final class ContinentVistaTest {
    private static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    private static Map<UrbanScene.ModelInstance,Integer> counts(List<UrbanScene.ModelInstance> placements) {
        var counts=new HashMap<UrbanScene.ModelInstance,Integer>();
        for(var placement:placements)counts.merge(placement,1,Integer::sum);
        return counts;
    }
    public static void main(String[] args)throws Exception {
        for(long seed:new long[]{20261020L,75L}){
            World world=new World(seed);
            ContinentVista land=new ContinentVista(world);
            check(Math.abs(land.sample(0,77).elevation()+ContinentVista.FOUNDATION_DEPTH)<.000001,
                "West terrain must meet lower foundation");
            check(Math.abs(land.sample(World.SIZE,77).elevation()+ContinentVista.FOUNDATION_DEPTH)<.000001,
                "East terrain must meet lower foundation");
            check(land.sample(66,66).elevation()==0,"City street grade changed");
            for(int side=0;side<4;side++)for(int step=1;step<=96;step++){
                double d=step*.25,prev=d-.25;
                double x=side==0?-d:side==1?World.SIZE+d:66;
                double y=side==2?-d:side==3?World.SIZE+d:66;
                double px=side==0?-prev:side==1?World.SIZE+prev:66;
                double py=side==2?-prev:side==3?World.SIZE+prev:66;
                check(Math.abs(land.sample(x,y).elevation()-land.sample(px,py).elevation())<.70,
                    "Ripped terrain transition at side "+side+" step "+step);
            }
            // Every cardinal transition must meet the next world surface
            // smoothly at the 24m blend boundary, not jump to City A's plateau.
            for(int side=0;side<4;side++)for(int along=4;along<World.SIZE-4;along+=12){
                double a=ContinentVista.EMBANKMENT_WIDTH-.001;
                double b=ContinentVista.EMBANKMENT_WIDTH+.001;
                double ax=side==0?-a:side==1?World.SIZE+a:along;
                double az=side==2?-a:side==3?World.SIZE+a:along;
                double bx=side==0?-b:side==1?World.SIZE+b:along;
                double bz=side==2?-b:side==3?World.SIZE+b:along;
                check(Math.abs(land.sample(ax,az).elevation()-
                    land.sample(bx,bz).elevation())<.05,
                    "Abrupt city plate / world terrain handoff side="+side+" along="+along);
            }
            var foundation=land.foundations();
            check(foundation.size()==World.SIZE*8-8,
                "Foundation must surround city but leave both existing gates open");
            check(Math.abs(land.sample(-.01,2).elevation())<.01,"West gate is a cliff");
            check(Math.abs(land.sample(2,-.01).elevation())<.01,"North gate is a cliff");
            check(land.sample(-10,2).elevation()<land.sample(-.01,2).elevation(),
                "West gate lacks sloped approach");
            check(land.sample(2,-10).elevation()<land.sample(2,-.01).elevation(),
                "North gate lacks sloped approach");
            for(var block:foundation){
                check(block.heightOffset()==-1||block.heightOffset()==-2,"Foundation above street level");
                check(KenneyAssetPack.load().modelNames().contains(block.model()+".glb"),"Unlicensed foundation mesh");
                check(!block.solid(),"Render-only foundation changed host collision");
            }
            var patches=land.patches();
            check(patches.size()>=40&&patches.size()<=170,"Terrain sector count outside bounded cache");
            int triangles=0;
            for(ContinentVista.Patch p:patches){
                check(p.vertexData().length==p.triangles()*3*ContinentVista.STRIDE,
                    "Unaligned GPU terrain vertex buffer");
                check(p.triangles()>0,"Empty terrain chunk");
                triangles+=p.triangles();
                for(float f:p.vertexData())check(Float.isFinite(f),"Terrain contains NaN/inf");
            }
            check(triangles>10000,"The void beyond the 132x132 city is not filled");
            check(land.sample(-30,25).biome()!=null&&land.sample(160,166).biome()!=null,
                "Continent samples missing biome");
            var foliage=land.foliage();
            check(foliage.equals(land.foliage()),"Foliage is not seeded repeatably");
            var source=KenneyAssetPack.load().modelNames();
            int sourceTrees=0;
            for(var p:foliage){
                check(p.x()<0||p.y()<0||p.x()>=World.SIZE||p.y()>=World.SIZE,
                    "Wilderness vegetation spawned over authored city");
                check(!p.solid(),"Preview-only trees cannot silently acquire server collision");
                check(source.contains(p.model()+".glb"),"Wilderness mesh absent from source kit");
                check(Math.abs(p.heightOffset()-land.sample(p.x(),p.y()).elevation())<.001,
                    "Tree root does not follow terrain elevation");
                sourceTrees++;
            }
            check(sourceTrees>=5,"No continental woodland generated");
            UrbanScene gpuScene=new UrbanScene(world,land.scenery());
            // Use the rendered city as the baseline, including mounted cargo and room fixtures.
            var expected=new ArrayList<>(new UrbanScene(world).instances());
            for(var layer:List.of(foundation,foliage))for(var prop:layer)
                expected.add(new UrbanScene.ModelInstance(prop.model(),prop.x(),prop.y(),prop.heading(),
                    prop.scale(),1,prop.heightOffset()));
            check(counts(expected).equals(counts(gpuScene.instances())),
                "GPU wilderness scene lost, duplicated or moved a placement");
            System.out.println("PASS ContinentVistaTest seed="+seed+" patches="+patches.size()+
                " triangles="+triangles+" wildernessTrees="+sourceTrees);
        }
    }
}
