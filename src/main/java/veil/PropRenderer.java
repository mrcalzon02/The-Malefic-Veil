package veil;

import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.geom.NoninvertibleTransformException;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.*;
import javax.imageio.ImageIO;

/**
 * First real static-GLB pass: projects source mesh triangles in the raycast camera,
 * uses per-column wall depth masks, source material IDs and model-instance transforms.
 * Perspective texturing, per-pixel z buffer, skinned animation: later release gate.
 */
public final class PropRenderer {
    private static final double FOV=1.18, TAN=Math.tan(FOV/2), NEAR=.07;
    private static final int FOLIAGE_SHADE_STEPS=16;
    private static final Map<String,BufferedImage[]> FOLIAGE_IMAGES=new HashMap<>();
    private static final Map<String,BufferedImage> KENNEY_IMAGES=new HashMap<>();
    private static final Set<String> ARSENAL_MODELS=Arrays.stream(ArsenalCatalog.WEAPONS)
        .map(ArsenalCatalog.Weapon::id).collect(java.util.stream.Collectors.toUnmodifiableSet());
    private int drawDistance=76, highDetailDistance=32, meshBudget=300;
    private double eyeHeight=1.65, pitch=0;
    private UrbanLighting lighting;
    private WorldDayNight.Conditions time;

    public void setLighting(UrbanLighting lighting,WorldDayNight.Conditions time){
        this.lighting=Objects.requireNonNull(lighting);
        this.time=Objects.requireNonNull(time);
    }
    public void setCamera(double height,double angle){
        if(!Double.isFinite(height)||!Double.isFinite(angle)||Math.abs(angle)>1.52)
            throw new IllegalArgumentException("Invalid view pose");
        eyeHeight=height;
        // The explicit inspection projection tilts down for a positive pitch.
        pitch=-angle;
    }
    public void setBudgets(PerformanceSettings settings){
        drawDistance=settings.propDistance;
        highDetailDistance=settings.highDetailDistance;
        meshBudget=settings.meshBudget;
    }
    private record Face(int[] px,int[] py,int color,double depth,double wallDepth,double opacity,
                        GlbMesh.Surface source,BufferedImage atlas,double shade){}
    private record ClipVertex(double side,double elevation,double depth,double forward,float u,float v){
        ClipVertex intersectNear(ClipVertex other){
            double t=(NEAR-depth)/(other.depth-depth);
            return new ClipVertex(side+(other.side-side)*t,elevation+(other.elevation-elevation)*t,
                NEAR,forward+(other.forward-forward)*t,(float)(u+(other.u-u)*t),
                (float)(v+(other.v-v)*t));
        }
    }
    private static ClipVertex[] clipNear(double[][] view,GlbMesh.Surface uv){
        var triangle=new ClipVertex[]{
            vertex(view[0],uv.au(),uv.av()),vertex(view[1],uv.bu(),uv.bv()),
            vertex(view[2],uv.cu(),uv.cv())};
        var polygon=new ClipVertex[4];
        int size=0;
        ClipVertex previous=triangle[2];
        for(ClipVertex current:triangle){
            boolean inside=current.depth()>=NEAR,wasInside=previous.depth()>=NEAR;
            if(wasInside!=inside)polygon[size++]=previous.intersectNear(current);
            if(inside)polygon[size++]=current;
            previous=current;
        }
        return Arrays.copyOf(polygon,size);
    }
    private static ClipVertex vertex(double[] view,float u,float v){
        return new ClipVertex(view[0],view[1],view[2],view[3],u,v);
    }
    private static void setView(double[] view,ClipVertex vertex){
        view[0]=vertex.side();
        view[1]=vertex.elevation();
        view[2]=vertex.depth();
        view[3]=vertex.forward();
    }
    private static synchronized BufferedImage kenneyImage(String texture)throws IOException{
        BufferedImage image=KENNEY_IMAGES.get(texture);
        if(image==null){
            image=ImageIO.read(new ByteArrayInputStream(KenneyAssetPack.load().texture(texture)));
            if(image==null)throw new IOException("Invalid original Kenney texture: "+texture);
            KENNEY_IMAGES.put(texture,image);
        }
        return image;
    }
    private static synchronized BufferedImage foliageImage(String texture,double shade)throws IOException{
        int step=(int)Math.round(shade*FOLIAGE_SHADE_STEPS);
        var variants=FOLIAGE_IMAGES.computeIfAbsent(texture,id->new BufferedImage[FOLIAGE_SHADE_STEPS+1]);
        if(variants[step]!=null)return variants[step];
        BufferedImage source=kenneyImage(texture);
        var cutout=new BufferedImage(source.getWidth(),source.getHeight(),BufferedImage.TYPE_INT_ARGB);
        for (int y=0;y<source.getHeight();y++)for(int x=0;x<source.getWidth();x++){
            int pixel=source.getRGB(x,y);
            if((pixel>>>24)/255f<KenneyAssetPack.FOLIAGE_ALPHA_CUTOFF)continue;
            int r=((pixel>>16)&255)*step/FOLIAGE_SHADE_STEPS;
            int g=((pixel>>8)&255)*step/FOLIAGE_SHADE_STEPS;
            int b=(pixel&255)*step/FOLIAGE_SHADE_STEPS;
            cutout.setRGB(x,y,0xff000000|r<<16|g<<8|b);
        }
        return variants[step]=cutout;
    }
    /** Original source texel coordinates -> projected screen-space triangle. */
    private static AffineTransform atlasToScreen(Face face){
        GlbMesh.Surface uv=face.source();
        BufferedImage image=face.atlas();
        double u0=uv.au()*image.getWidth(),v0=GlbMesh.gpuAtlasV(uv.texture(),uv.av())*image.getHeight();
        double u1=uv.bu()*image.getWidth(),v1=GlbMesh.gpuAtlasV(uv.texture(),uv.bv())*image.getHeight();
        double u2=uv.cu()*image.getWidth(),v2=GlbMesh.gpuAtlasV(uv.texture(),uv.cv())*image.getHeight();
        double du1=u1-u0,dv1=v1-v0,du2=u2-u0,dv2=v2-v0;
        double det=du1*dv2-du2*dv1;
        if(!Double.isFinite(det)||Math.abs(det)<1e-8)return null;
        double dx1=face.px()[1]-face.px()[0],dx2=face.px()[2]-face.px()[0];
        double dy1=face.py()[1]-face.py()[0],dy2=face.py()[2]-face.py()[0];
        double a=(dx1*dv2-dx2*dv1)/det,b=(dx2*du1-dx1*du2)/det;
        double d=(dy1*dv2-dy2*dv1)/det,e=(dy2*du1-dy1*du2)/det;
        return new AffineTransform(a,d,b,e,face.px()[0]-a*u0-b*v0,
            face.py()[0]-d*u0-e*v0);
    }
    private static void drawRepeatingCutout(Graphics2D target,Polygon triangle,AffineTransform uv,BufferedImage atlas){
        // Kenney's native foliage has negative UVs and park trees can cross
        // dozens of repeats. Let Java2D repeat the pixels within the triangle.
        Graphics2D sourceSpace=(Graphics2D)target.create();
        try{
            Shape shape=uv.createInverse().createTransformedShape(triangle);
            sourceSpace.transform(uv);
            sourceSpace.setPaint(new TexturePaint(atlas,new Rectangle2D.Double(0,0,atlas.getWidth(),atlas.getHeight())));
            sourceSpace.fill(shape);
        }catch(NoninvertibleTransformException ex){
            // An effectively edge-on triangle has no visible area.
        }finally{
            sourceSpace.dispose();
        }
    }
    public int draw(Graphics2D g,UrbanScene scene,double playerX,double playerY,
                    double heading,double[] wallDepth,int width,int height){
        return draw(g,scene.models(),scene.nearby(playerX,playerY,drawDistance+7),
            playerX,playerY,heading,wallDepth,width,height);
    }
    /** Shared projection for licensed environment geometry and authored gameplay meshes. */
    public int draw(Graphics2D g,Map<String,GlbMesh> models,
                    java.util.List<UrbanScene.ModelInstance> instances,
                    double playerX,double playerY,double heading,double[] wallDepth,
                    int width,int height){
        return draw(g,models,instances,playerX,playerY,heading,wallDepth,
            width,height,eyeHeight,pitch);
    }
    /**
     * Explicit inspection camera. A positive pitch tilts toward the ground.
     * The gameplay setter converts the live look-up convention before drawing.
     */
    public int draw(Graphics2D g,Map<String,GlbMesh> models,
                    java.util.List<UrbanScene.ModelInstance> instances,
                    double playerX,double playerY,double heading,double[] wallDepth,
                    int width,int height,double eyeHeight,double pitch){
        if(!Double.isFinite(eyeHeight)||!Double.isFinite(pitch)||
           Math.abs(pitch)>1.52)throw new IllegalArgumentException("Invalid camera pitch");
        final double cp=Math.cos(pitch),sp=Math.sin(pitch);
        final double ch=Math.cos(heading),sh=Math.sin(heading);
        java.util.List<UrbanLighting.Light> nearby=lighting==null?java.util.List.of():
            lighting.nearby(playerX,eyeHeight,playerY,8);
        double ambient=time==null?1:.19+.81*time.daylight();
        double streetStrength=time==null?0:time.lampStrength();
        double[][] view=new double[3][4];
        java.util.List<Face> faces=new ArrayList<>();
        // One depth threshold per column per frame, not one expensive trig call
        // for every column of every Kenney source triangle.
        double[] visibleDepth=new double[width];
        double focal=width/(2*TAN);
        for(int col=0;col<width;col++){
            double angle=Math.atan(((col+.5)/width-.5)*2*TAN);
            visibleDepth[col]=wallDepth[col]*Math.cos(angle);
        }
        int meshCount=0;
        int triangleBudget=Math.min(14000,Math.max(1500,meshBudget*115));
        int submittedTriangles=0;
        for(UrbanScene.ModelInstance placement:instances){
            if(placement.opacity()<=0)continue;
            double dx=placement.x()-playerX,dy=placement.y()-playerY;
            double dist=Math.hypot(dx,dy);
            if(dist>drawDistance)continue;
            GlbMesh mesh=models.get(placement.model());
            if(mesh==null)continue;
            float[] bounds=mesh.bounds();
            double scale=placement.scale();
            double radius=Math.hypot(Math.max(Math.abs(bounds[0]),Math.abs(bounds[3])),
                Math.max(Math.abs(bounds[2]),Math.abs(bounds[5])))*scale;
            double low=placement.heightOffset()+scale*bounds[1]-eyeHeight;
            double high=placement.heightOffset()+scale*bounds[4]-eyeHeight;
            double right=-sh*dx+ch*dy,forward=ch*dx+sh*dy;
            double farSide=(forward+radius)*cp-Math.min(low*sp,high*sp);
            if(farSide<NEAR||Math.abs(right)>farSide*TAN+radius)continue;
            if(meshCount>=meshBudget)break;
            meshCount++;
            String modelId=placement.model();
            if(modelId.endsWith(MaleficVeil.DOWNED_ACTOR_SUFFIX))
                modelId=modelId.substring(0,modelId.length()-MaleficVeil.DOWNED_ACTOR_SUFFIX.length());
            boolean authoredAtlas=ARSENAL_MODELS.contains(modelId)||
                PsxCharacterMeshes.isImported(modelId)||
                modelId.startsWith(MaleficVeil.WARDEN_POSE_PREFIX + "-")||
                UrbanLighting.ROOM_FIXTURE.equals(placement.model());
            boolean roof=UrbanScene.isRoof(placement);
            boolean raisedWall=placement.heightOffset()>0&&
                (placement.model().startsWith("city-wall-")||placement.model().startsWith("city-upper-")||
                    placement.model().startsWith("wall-"));
            boolean useGroundMask=!roof&&!raisedWall&&!UrbanLighting.ROOM_FIXTURE.equals(placement.model());
            boolean deck=CityStructures.isDeck(placement.model());
            double yaw=placement.heading(),cy=Math.cos(yaw),sy=Math.sin(yaw);
            for(GlbMesh.Surface surface:mesh.surfaces()){
                if(submittedTriangles>=triangleBudget)break;
                GlbMesh.Triangle f=surface.triangle();
                int inFront=0;
                for(int i=0;i<3;i++){
                    float vx=i==0?f.ax():i==1?f.bx():f.cx();
                    float vy=i==0?f.ay():i==1?f.by():f.cy();
                    float vz=i==0?f.az():i==1?f.bz():f.cz();
                    double a=dx+(vx*cy-vz*sy)*scale,b=dy+(vx*sy+vz*cy)*scale;
                    double horizontal=ch*a+sh*b;
                    double vertical=vy*scale+placement.heightOffset()-eyeHeight;
                    view[i][0]=-sh*a+ch*b;
                    view[i][1]=vertical*cp+horizontal*sp;
                    view[i][2]=horizontal*cp-vertical*sp;
                    view[i][3]=horizontal;
                    if(view[i][2]>=NEAR)inFront++;
                }
                if(inFront==0)continue;
                ClipVertex[] clipped=inFront==3?null:clipNear(view,surface);
                int count=clipped==null?1:clipped.length-2;
                for(int triangle=0;triangle<count&&submittedTriangles<triangleBudget;triangle++){
                    var projected=surface;
                    if(clipped!=null){
                        ClipVertex a=clipped[0],b=clipped[triangle+1],c=clipped[triangle+2];
                        setView(view[0],a);setView(view[1],b);setView(view[2],c);
                        projected=new GlbMesh.Surface(f,surface.texture(),a.u(),a.v(),b.u(),b.v(),c.u(),c.v(),
                            surface.tintRgb(),surface.alphaMode(),surface.opacity(),surface.alphaCutoff());
                    }
                    int[] sx=new int[3],screenY=new int[3];
                    double minForward=Double.POSITIVE_INFINITY,meanForward=0,meanDepth=0;
                    for(int i=0;i<3;i++){
                        double z=view[i][2],horizontal=view[i][3];
                        minForward=Math.min(minForward,horizontal);
                        meanForward+=horizontal;
                        meanDepth+=z;
                        sx[i]=(int)Math.round(width*.5+view[i][0]/z*focal);
                        screenY[i]=(int)Math.round(height*.5-view[i][1]/z*focal);
                    }
                    int lo=Math.max(0,Math.min(sx[0],Math.min(sx[1],sx[2])));
                    int hi=Math.min(width-1,Math.max(sx[0],Math.max(sx[1],sx[2])));
                    if(lo>hi||(sx[0]==sx[1]&&sx[1]==sx[2])||
                       Math.max(screenY[0],Math.max(screenY[1],screenY[2]))<0||
                       Math.min(screenY[0],Math.min(screenY[1],screenY[2]))>=height)continue;
                    // Ground collision columns have no storey height. Elevated
                    // architecture is occluded by the actual sorted mesh faces.
                    boolean exposed=!useGroundMask;
                    for(int col=lo;!exposed&&col<=hi;col++)
                        exposed=minForward<visibleDepth[col];
                    if(!exposed)continue;
                    int source=f.rgb();
                    double rangeFade=Math.max(.31,1-dist/27);
                    double brightness=0;
                    if(!nearby.isEmpty()){
                        double vx=(f.ax()+f.bx()+f.cx())*scale/3;
                        double vz=(f.az()+f.bz()+f.cz())*scale/3;
                        double vxWorld=placement.x()+vx*cy-vz*sy;
                        double vzWorld=placement.y()+vx*sy+vz*cy;
                        double vyWorld=placement.heightOffset()+(f.ay()+f.by()+f.cy())*scale/3;
                        brightness=lighting.brightnessAt(nearby,vxWorld,vyWorld,vzWorld,streetStrength);
                    }
                    double shade=Math.min(1,rangeFade*(ambient+brightness));
                    int r=(int)(((source>>16)&255)*Math.min(1,rangeFade*(ambient*.75+brightness)));
                    int green=(int)(((source>>8)&255)*Math.min(1,rangeFade*(ambient*.88+brightness)));
                    int blue=(int)((source&255)*shade);
                    if(time==null||time.daylight()>.99){
                        r=(int)(((source>>16)&255)*shade);
                        green=(int)(((source>>8)&255)*shade);
                    }
                    BufferedImage atlas=null;
                    String texture=surface.texture();
                    int lens=UrbanLighting.lensType(placement.model(),f);
                    if(lens==2||(lens==1&&streetStrength>.04)){
                        double emission=lens==2?1:streetStrength;
                        r=Math.max(r,(int)(250*emission));
                        green=Math.max(green,(int)(212*emission));
                        blue=Math.max(blue,(int)(153*emission));
                        texture=null;
                    }
                    try{
                        if(KenneyAssetPack.isFoliageAtlas(texture))atlas=foliageImage(texture,shade);
                        else if(texture!=null){
                            if(deck)atlas=kenneyImage(texture);
                            else if(authoredAtlas||texture.startsWith("ggbot-"))atlas=mesh.textureImage(texture);
                        }
                    }catch(IOException e){
                        throw new IllegalStateException("Broken model PNG atlas: "+placement.model(),e);
                    }
                    faces.add(new Face(sx,screenY,(r<<16)|(green<<8)|blue,meanDepth/3,
                        useGroundMask?meanForward/3:Double.NEGATIVE_INFINITY,
                        placement.opacity()*surface.opacity(),projected,atlas,shade));
                    submittedTriangles++;
                }
            }
        }
        faces.sort((a,b)->Double.compare(b.depth(),a.depth()));
        Shape old=g.getClip();
        Composite previous=g.getComposite();
        Object interpolation=g.getRenderingHint(RenderingHints.KEY_INTERPOLATION);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        for(Face face:faces){
            // Painter's order for static props; background wall always stays authoritative.
            Polygon triangle=new Polygon(face.px(),face.py(),3);
            int min=Math.max(0,Math.min(face.px()[0],Math.min(face.px()[1],face.px()[2])));
            int max=Math.min(width-1,Math.max(face.px()[0],Math.max(face.px()[1],face.px()[2])));
            if(min>max)continue;
            g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER,
                (float)Math.max(0,Math.min(1,face.opacity()))));
            g.setColor(new Color(face.color()));
            // Coalesce contiguous visible columns into clipping runs. Creating
            // one java.awt.geom.Area per column was pathological for large cities.
            int run=-1;
            for(int col=min;col<=max+1;col++){
                boolean visible=col<=max&&face.wallDepth()<visibleDepth[col];
                if(visible&&run<0)run=col;
                else if(!visible&&run>=0){
                    g.setClip(run,0,col-run,height);
                    if(old!=null)g.clip(old);
                    if(face.atlas()!=null){
                        // Clip the original PNG atlas to the projected triangle.
                        // Affine PSX UV mapping preserves the artist's per-corner UVs;
                        // painting one sampled color over an entire face does not.
                        g.clip(triangle);
                        AffineTransform uv=atlasToScreen(face);
                        if(KenneyAssetPack.isFoliageAtlas(face.source().texture())){
                            if(uv!=null)drawRepeatingCutout(g,triangle,uv,face.atlas());
                        }else if(uv==null){
                            g.setColor(new Color(face.color()));
                            g.fillPolygon(triangle);
                        }else{
                            g.drawImage(face.atlas(),uv,null);
                            if(face.shade()<.999){
                                g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER,
                                    (float)Math.max(0,Math.min(1,face.opacity()*(1-face.shade())))));
                                g.setColor(Color.BLACK);
                                g.fillPolygon(triangle);
                                g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER,
                                    (float)Math.max(0,Math.min(1,face.opacity()))));
                            }
                        }
                    }else g.fillPolygon(triangle);
                    run=-1;
                }
            }
        }
        g.setClip(old);
        g.setComposite(previous);
        if(interpolation==null)g.getRenderingHints().remove(RenderingHints.KEY_INTERPOLATION);
        else g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,interpolation);
        return meshCount;
    }
}
