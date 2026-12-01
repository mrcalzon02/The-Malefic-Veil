package veil;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Verifies the software renderer's actual CC0 UV card leaves holes in front of the street. */
public final class FoliageCutoutTest {
    private static final int WIDTH=320, HEIGHT=240;
    private static final int BACKGROUND=0xff8196b0;

    private FoliageCutoutTest() {}

    public static void main(String[] args) throws Exception {
        for (String id : List.of("tree-shrub", "tree-pine-small")) {
            GlbMesh original=GlbMesh.asset(id);
            check(original.surfaces().stream().anyMatch(face ->
                KenneyAssetPack.isFoliageAtlas(face.texture()) && Math.min(face.au(),face.bu())<0),
                "Expected the stock repeat-wrapped foliage UV layout");
            var cutout=draw(id,original);
            var solid=draw(id,GlbMesh.authored(original.triangles()));
            int area=0, holes=0, leaf=0;
            for(int y=0;y<HEIGHT;y++)for(int x=0;x<WIDTH;x++){
                if(solid.getRGB(x,y)==BACKGROUND)continue;
                area++;
                if(cutout.getRGB(x,y)==BACKGROUND)holes++;
                else leaf++;
            }
            check(area>2500 && holes>area/5 && leaf>area/7,
                id+" requires both surviving leaf pixels and clear holes in its real UV card");
            System.out.println("PASS "+id+" foliage cutout: "+leaf+" leaf pixels, "+holes+" clear holes");
        }
    }

    private static BufferedImage draw(String id,GlbMesh mesh) {
        BufferedImage result=new BufferedImage(WIDTH,HEIGHT,BufferedImage.TYPE_INT_RGB);
        var graphics=result.createGraphics();
        try {
            graphics.setColor(new Color(BACKGROUND));
            graphics.fillRect(0,0,WIDTH,HEIGHT);
            double[] walls=new double[WIDTH];
            Arrays.fill(walls,30.);
            new PropRenderer().draw(graphics,Map.of(id,mesh),List.of(new UrbanScene.ModelInstance(id,3,0,0,3,1,0)),
                0,0,0,walls,WIDTH,HEIGHT,.6,0);
        } finally {
            graphics.dispose();
        }
        return result;
    }

    private static void check(boolean valid,String reason) {
        if(!valid)throw new AssertionError(reason);
    }
}
