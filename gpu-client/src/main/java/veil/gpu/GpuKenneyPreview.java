package veil.gpu;

import com.badlogic.gdx.ApplicationAdapter;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.*;
import com.badlogic.gdx.graphics.g2d.BitmapFont;
import com.badlogic.gdx.graphics.g2d.GlyphLayout;
import com.badlogic.gdx.utils.Align;
import com.badlogic.gdx.graphics.PixmapIO;
import com.badlogic.gdx.graphics.g2d.SpriteBatch;
import com.badlogic.gdx.graphics.glutils.FrameBuffer;
import com.badlogic.gdx.graphics.glutils.ShaderProgram;
import com.badlogic.gdx.math.Matrix3;
import com.badlogic.gdx.math.Matrix4;
import com.badlogic.gdx.math.Vector3;
import veil.*;

import java.util.*;
import org.beckenburg.editor.EditorHistory;
import java.awt.event.KeyEvent;

/**
 * Hardware-instanced PSX resolution rendering from the REAL, seed-generated
 * Kenney city, not a second world generator or decorative cube substitutes.
 *
 * Gallery/smoke remain deterministic captures, while the production path
 * receives authoritative snapshots from MaleficVeil's original game loop.
 */
public final class GpuKenneyPreview extends ApplicationAdapter {
    static final int WIDTH=640, HEIGHT=400;
    static final int MAX_VISIBLE_MODELS=45000; // No circular cutoff through the 30k+ authored city
    static final String VERTEX_SHADER="""
        #version 330 core
        in vec3 a_position;
        in vec4 a_color;
        in vec2 a_texcoord;
        in vec4 a_instance;
        in vec3 a_extra;
        in vec3 a_normal;
        uniform mat4 u_projView;
        uniform vec3 u_eye;
        out vec4 v_color;
        out float v_distance;
        out vec3 v_world;
        out vec2 v_texcoord;
        out vec3 v_normal;
        out float v_exposure;
        void main() {
            float cs=cos(a_instance.z),sn=sin(a_instance.z);
            vec3 scaled=a_position*a_instance.w;
            vec3 world=vec3(
                a_instance.x+scaled.x*cs-scaled.z*sn,
                scaled.y+a_extra.y,
                a_instance.y+scaled.x*sn+scaled.z*cs);
            gl_Position=u_projView*vec4(world,1.0);
            v_color=vec4(a_color.rgb,a_color.a*a_extra.x);
            v_distance=length(world-u_eye);
            v_world=world;
            v_texcoord=a_texcoord;
            v_normal=normalize(vec3(a_normal.x*cs-a_normal.z*sn,
                a_normal.y,a_normal.x*sn+a_normal.z*cs));
            v_exposure=a_extra.z;
        }
        """;
    static final String FRAGMENT_SHADER="""
        #version 330 core
        in vec4 v_color;
        in float v_distance;
        in vec3 v_world;
        in vec2 v_texcoord;
        in vec3 v_normal;
        in float v_exposure;
        uniform float u_weatherRain;
        uniform float u_weatherSnow;
        uniform int u_roofVisibilityAudit;
        uniform int u_viewModel;
        uniform mat3 u_viewModelNormal;
        uniform sampler2D u_diffuse;
        uniform int u_textured;
        uniform int u_alphaMode;
        uniform float u_alphaCutoff;
        uniform float u_fogFar;
        uniform float u_ambient;
        uniform float u_lampStrength;
        uniform int u_lightCount;
        uniform vec4 u_pointLights[8];
        uniform vec4 u_lightBounds[8];
        uniform vec2 u_lightPower[8];
        uniform int u_lens;
        uniform vec3 u_haze;
        uniform vec3 u_dayTint;
        out vec4 fragColor;
        void main() {
            vec4 diffuse=u_textured!=0?texture(u_diffuse,v_texcoord):vec4(1.0);
            float alpha=u_alphaMode==0?v_color.a:diffuse.a*v_color.a;
            if(u_alphaMode==1&&alpha<u_alphaCutoff)discard;
            if(u_alphaMode==2&&alpha<=0.001)discard;
            // CI-only: render the original instanced city with its real depth
            // occluders, encoding which source material actually wins a pixel.
            // The normal gameplay pass always keeps this uniform at zero.
            if(u_roofVisibilityAudit!=0){
                fragColor=v_exposure<0.5?vec4(0.0,1.0,0.0,1.0):
                    vec4(1.0,0.0,0.0,1.0);
                return;
            }
            vec3 sourceColor=v_color.rgb*diffuse.rgb;
            if(u_viewModel!=0){
                vec3 normal=normalize(u_viewModelNormal*v_normal);
                float key=max(0.0,dot(normal,normalize(vec3(-.49,.76,.70))));
                float fill=max(0.0,dot(normal,normalize(vec3(.72,.16,.34))));
                vec3 light=vec3(.81,.83,.87)+vec3(.60,.52,.43)*key+vec3(.18,.21,.28)*fill;
                vec3 visible=pow(sourceColor,vec3(.78))*light;
                fragColor=vec4(min(visible,vec3(1.0)),u_alphaMode==1?1.0:alpha);
                return;
            }
            vec3 illumination=vec3(0.0);
            for(int i=0;i<8;i++){
                if(i>=u_lightCount)break;
                vec4 lamp=u_pointLights[i];
                vec2 power=u_lightPower[i];
                bool room=power.y>=0.0;
                if(room){
                    vec4 area=u_lightBounds[i];
                    if(any(lessThan(v_world.xz,area.xy))||any(greaterThan(v_world.xz,area.zw))||
                       v_world.y<power.y-.035||v_world.y>power.y+2.81)continue;
                }else if(v_exposure<.5)continue;
                vec3 offset=lamp.xyz-v_world;
                float separation=length(offset);
                if(separation>=lamp.w)continue;
                vec3 direction=offset/max(.001,separation);
                // The street fixture's lens faces down. Its beam fades at
                // grazing angles instead of projecting a flat height cutoff.
                float beam=room?1.0:smoothstep(0.0,.34,direction.y);
                float falloff=1.0-smoothstep(lamp.w*.5,lamp.w,separation);
                float facing=.28+.72*abs(dot(v_normal,direction));
                float intensity=beam*falloff*facing*power.x/(1.0+.055*separation*separation);
                vec3 color=room?vec3(1.00,.84,.61):vec3(1.00,.78,.51);
                illumination+=color*intensity*(room?1.65:u_lampStrength*2.6);
            }
            // Roof cover cuts diffuse daylight. Point lights remain local to the
            // fixtures and ceiling levels that are actually placed in the city.
            vec3 brightness=u_dayTint*u_ambient*mix(.53,1.0,v_exposure)+illumination;
            // The original host-published weather colors actual licensed 3D
            // material surfaces; a roof triangle ray protects covered props.
            float wet=clamp(u_weatherRain,0.0,1.0)*v_exposure;
            float snow=clamp(u_weatherSnow,0.0,1.0)*v_exposure*
                pow(max(0.0,v_normal.y),2.0);
            sourceColor*=1.0-0.32*wet;
            sourceColor=mix(sourceColor,vec3(.86,.90,.94),.73*snow);
            vec3 shaded=sourceColor*min(brightness,vec3(1.85));
            if(u_lens!=0){
                vec3 glow=u_lens==2?vec3(.98,.84,.60):vec3(1.00,.85,.63)*u_lampStrength;
                shaded=max(shaded,glow);
            }
            float fog=smoothstep(u_fogFar*.35,u_fogFar,v_distance);
            fragColor=vec4(mix(shaded,u_haze,fog),u_alphaMode==1?1.0:alpha);
        }
        """;

    private static final class GpuModel {
        final Mesh mesh;
        final int vertexCount;
        final int capacity;
        final Texture texture;
        final MaterialGroup material;
        final float centerX, centerY, centerZ;
        GpuModel(Mesh mesh,int vertexCount,int capacity,Texture texture, MaterialGroup material,
                 float centerX,float centerY,float centerZ){
            this.mesh=mesh;this.vertexCount=vertexCount;this.capacity=capacity;
            this.texture=texture;
            this.material=material;
            this.centerX=centerX;this.centerY=centerY;this.centerZ=centerZ;
        }
    }
    private record LocalPlane(int x,int y,int z,int normalDistance) {}
    private record MaterialGroup(String texture,GlbMesh.AlphaMode mode,float cutoff,LocalPlane plane,int lens) {}
    private record BlendedDraw(GpuModel model,FloatList transforms,int at,double depth) {}
    private static final Set<String> LEGACY_ALPHA_TEXTURES=Set.of("bars.png","signs.png");
    private static final class FloatList {
        float[] values=new float[96];
        int size;
        void append(UrbanScene.ModelInstance instance){
            append(instance,0);
        }
        void append(UrbanScene.ModelInstance instance,float exposure){
            if(size+7>values.length)values=Arrays.copyOf(values,values.length*2);
            values[size++]=(float)instance.x();
            values[size++]=(float)instance.y();
            values[size++]=(float)instance.heading();
            values[size++]=(float)instance.scale();
            values[size++]=(float)instance.opacity();
            values[size++]=(float)instance.heightOffset();
            values[size++]=exposure;
        }
    }

    private final long seed;
    private CityLayout.Version layoutVersion=CityLayout.Version.LEGACY;
    private final boolean smoke;
    private final boolean gallery;
    private final char focusCity;
    private final MaleficVeil gameplay;
    private final boolean playSmoke;
    private final boolean editorMode,editorSmoke;
    private java.nio.file.Path editorSmokeEvidence;
    private final boolean lanWaterSmoke=Boolean.getBoolean("veil.gpu.lanWaterSmoke");
    private int[] hostWaterDryPixels;
    private double hostWaterLevel;
    private MaleficEditorProject editorProject;
    private veil.WorldCreationConfig editorWorld;
    private MaleficEditorDock editorDock;
    private EditorHistory<MaleficEditorProject.Snapshot> editorTestHistory;
    private String smokeObject;
    private String smokeWater;
    private int[] smokeWaterBeforePixels;
    private int[] smokeWaterEditedPixels;
    private int[] smokeWaterMovedPixels;
    private String smokeWaterBeforeRevision;
    private String smokeWaterUndoRevision;
    // Test-only controlled camera pair: a saved authored water polygon spans
    // genuine City A roofs and pavement; sample original opaque GL depth.
    private boolean editorRoofWaterOff;
    private int[] editorRoofBaselinePixels;
    private int[] editorRoofUnrefractedPixels;
    private boolean editorRoofRefractionOff;
    private java.nio.FloatBuffer editorRoofDepth;
    private double editorRoofWaterLevel;
    private String editorRoofWaterId;
    private final Set<Integer> liveHeld=new HashSet<>();
    private long firstSmokeFrames;
    private int smokeStartingAmmo=-1;
    private final boolean vehicleCabProof=Boolean.getBoolean("veil.gpu.vehicleCabProof");
    private boolean cabProofWithoutGlass;
    private int[] cabProofGlassPixels;
    private GalleryView[] galleryViews;
    private int galleryIndex;
    private int visibleTerrainPatches;
    private int visibleTerrainTriangles;
    private long oceanBenchmarkPreviousNs;
    private final java.util.List<Double> oceanBenchmarkFrameMs=new java.util.ArrayList<>();
    private final java.util.List<Double> oceanBaselineFrameMs=new java.util.ArrayList<>();
    private int[] oceanBaselinePixels;
    // Independent source parcel mask for the fixed-seed GPU wet/dry proof.
    private VeilOcean coastalSource;
    private World world;
    private UrbanScene scene;
    private ShaderProgram shader;
    private PerspectiveCamera camera, weaponCamera;
    private final Matrix4 weaponProjection=new Matrix4();
    private final Matrix4 weaponPlacement=new Matrix4();
    private final Matrix4 weaponPart=new Matrix4();
    private final Matrix4 posedWeaponPart=new Matrix4();
    private final Matrix3 weaponNormal=new Matrix3();
    private final float[] heldPose={0,0,0,1,1,0,0};
    private int lastWeapon=-1, lastWeaponAction;
    private long lastWeaponActionAt, weaponMotionStart;
    private FrameBuffer framebuffer;
    private int renderWidth=WIDTH;
    private SpriteBatch sprites;
    private BitmapFont font;
    private GpuSkybox skybox;
    private GpuContinentTerrain terrain;
    private GpuOcean ocean;
    private Texture weatherPixel;
    private double oceanSeconds;
    private Texture cityMapTexture,continentMapTexture;
    private UrbanLighting lighting;
    private GpuRoofExposure roofExposure;
    private final boolean weatherMaterialProof=Boolean.getBoolean("veil.gpu.weatherMaterialProof");
    private int[] weatherClearPixels;
    private int[] weatherCoveredClearPixels,weatherOpenClearPixels;
    private int[] weatherFullClearPixels,weatherVisibilityMask;
    private WeatherCamera weatherCamera;
    private PsxHorrorMenu menu;
    private final Map<String,List<GpuModel>> models=new LinkedHashMap<>();
    private final Map<String,Texture> materialTextures=new HashMap<>();
    private final Map<String,FloatList> visible=new LinkedHashMap<>();
    private double x=1.5,y=1.5,heading=0.2;
    private float visualDistance=145f;
    private int frames,visibleInstances,drawCalls;
    private int activeLights,maxLights=8,timeSpeed=1;
    private long worldTimeMs=WorldDayNight.DAY_MS/2;
    private final float[] lightUniforms=new float[8*4];
    private final float[] lightBounds=new float[8*4];
    private final float[] lightPower=new float[8*2];
    private WorldDayNight.Conditions environment=WorldDayNight.atHour(12);
    private boolean shownFailure;
    private boolean showGpuPerf;
    private boolean controlHelpVisible;
    private final GlyphLayout hudText=new GlyphLayout();
    private boolean menuBackdrop;
    private Runnable launcherOverlay;
    /** Draw launcher text and city in one native framebuffer and orientation. */
    public void launcherOverlay(Runnable overlay){
        if(!menuBackdrop)throw new IllegalStateException("Launcher callback needs backdrop mode");
        launcherOverlay=overlay;
    }
    private GpuClientSettings clientSettings=GpuClientSettings.load();
    private GpuAudioBus audioBus;
    private double audioLastStepX=Double.NaN,audioLastStepZ=Double.NaN,audioStepDistance;
    private double lastAcousticX=Double.NaN,lastAcousticZ=Double.NaN;
    private float acousticCheckIn;
    private GpuAcousticSpace.Result acousticCache;
    private final GpuAudioEventGate audioEvents=new GpuAudioEventGate();
    private final GpuWorldAudioGate worldAudioEvents=new GpuWorldAudioGate();
    private final GpuDeployableAudioGate deployableAudioEvents=new GpuDeployableAudioGate();
    private final GpuVehicleAudioDynamics vehicleDynamics=new GpuVehicleAudioDynamics();
    private final GpuSpatialOcclusionGate spatialAudio=new GpuSpatialOcclusionGate();
    private final GpuCombatAudioGate combatAudioEvents=new GpuCombatAudioGate();
    private boolean gpuPrimaryFireHeld,gpuAlternateFireHeld;
    private GpuOverlayMenu gameplayMenu;
    private Runnable onReturnMain;
    public void audioBus(GpuAudioBus bus){this.audioBus=bus;}
    public void onReturnMain(Runnable callback){this.onReturnMain=callback;}
    public void auditPause(boolean paused){
        if(gameplayMenu==null)throw new IllegalStateException("No live gameplay overlay");
        gameplayMenu.auditPause(paused);
    }
    public void auditPanel(String id){
        if(gameplayMenu==null)throw new IllegalStateException("Not in live gameplay");
        gameplayMenu.auditPanel(id);
    }
    public com.badlogic.gdx.InputProcessor worldInputProcessor(){
        return gameplayMenu==null?null:gameplayMenu.inputProcessor();
    }
    private float menuTime;

    private double cameraHeight=1.65, cameraPitch=-.04;
    private ContinentVista vista;
    public GpuKenneyPreview(long seed,boolean smoke){this(seed,smoke,false);}
    public GpuKenneyPreview(long seed,boolean smoke,boolean gallery){
        this(seed,smoke,gallery,'A');
    }
    public GpuKenneyPreview(long seed,boolean smoke,boolean gallery,char site){
        this(seed,smoke,gallery,site,null,false,false,false);
    }
    public GpuKenneyPreview(MaleficVeil gameplay,boolean playSmoke){
        this(gameplay.gpuWorld().seed,false,false,'A',gameplay,playSmoke,false,false);
    }
    /** Same licensed GPU scene, with project-independent editor library attached. */
    public static GpuKenneyPreview editableWorld(long seed,boolean smoke){
        return editableWorld(seed,CityLayout.Version.LEGACY,smoke);
    }
    public static GpuKenneyPreview editableWorld(long seed,CityLayout.Version version,boolean smoke){
        GpuKenneyPreview view=new GpuKenneyPreview(seed,false,false,'A',null,false,true,smoke);
        view.layoutVersion=Objects.requireNonNull(version);
        return view;
    }
    public static GpuKenneyPreview editableWorld(veil.WorldCreationConfig world){
        GpuKenneyPreview view=editableWorld(world.seed(),world.cityLayout(),false);
        view.editorWorld=world;
        return view;
    }
    static GpuKenneyPreview editorSmokeWorld(long seed, java.nio.file.Path evidence) {
        GpuKenneyPreview view = editableWorld(seed, true);
        view.editorSmokeEvidence = Objects.requireNonNull(evidence);
        return view;
    }
    public static GpuKenneyPreview menuBackdrop(long seed){
        GpuKenneyPreview scene=new GpuKenneyPreview(seed,false,false,'A');
        scene.menuBackdrop=true;return scene;
    }
    public void clientSettings(GpuClientSettings settings){
        this.clientSettings=Objects.requireNonNull(settings);
        visualDistance=settings.distance;
        maxLights=settings.lights;
        if(camera!=null)camera.fieldOfView=settings.fieldOfView;
    }
    private GpuKenneyPreview(long seed,boolean smoke,boolean gallery,char site,
            MaleficVeil gameplay,boolean playSmoke,boolean editorMode,boolean editorSmoke){
        if(site<'A'||site>'G')throw new IllegalArgumentException("Unknown city "+site);
        this.seed=seed;this.smoke=smoke;this.gallery=gallery;focusCity=site;
        this.gameplay=gameplay;this.playSmoke=playSmoke;
        this.editorMode=editorMode;this.editorSmoke=editorSmoke;
    }
    /** Deterministic photography poses: no fabricated scenery or composited backgrounds. */
    private record GalleryView(String name,double x,double z,double elevation,
        double heading,double pitch,float distance,double hour){}
    private static final GalleryView[] GALLERY={
        new GalleryView("01-city-street",61.5,61.5,1.55,1.10,-.05f,48,12),
        new GalleryView("02-central-streets",61.5,61.5,3.1,0.67,-.15f,78,16.5),
        new GalleryView("03-urban-rooftops",66,66,43,0.45,-.81f,100,18.2),
        // Aerial distance must exceed camera altitude or the actual world
        // vanishes into fog even though its geometry is correctly loaded.
        new GalleryView("04-city-overhead",66,66,115,0.30,-1.42f,230,12),
        new GalleryView("05-city-woodland-edge",125,66,38,0.12,-.64f,100,10),
        new GalleryView("06-urban-night",61.5,61.5,40,0.42,-.80f,145,0),
        new GalleryView("07-outside-toward-city",-22,66,2.1,0,-.10f,165,12),
        new GalleryView("08-outside-woodland",-22,66,2.1,Math.PI,-.08f,165,12),
        new GalleryView("09-southern-foundation",66,-12,2.6,Math.PI/2,-.36f,150,10),
        new GalleryView("10-east-embankment",World.SIZE+14,66,4.0,Math.PI,-.48f,150,16)
    };
    /** Generated-city audit cameras point at the real ContinentLayout cell mask. */
    private GalleryView[] generatedCityViews(){
        ContinentLayout.City city=world.continent().cities().get(focusCity-'A');
        double cx=vista.cityCenterX(focusCity),cz=vista.cityCenterZ(focusCity);
        double west=cx-city.radiusX()*World.PARCEL_METERS-23;
        double north=cz-city.radiusY()*World.PARCEL_METERS-23;
        double platform=vista.cityPlates().plateHeight(focusCity);
        return new GalleryView[]{
            new GalleryView("01-generated-plate-overhead",cx,cz,platform+150,
                0,-1.48f,260,12),
            new GalleryView("02-generated-west-edge",west,cz,
                5.0,0,-.32f,240,12),
            new GalleryView("03-generated-north-edge",cx,north,
                5.0,Math.PI/2,-.32f,240,16),
            new GalleryView("04-generated-diagonal",west,north,
                27.0,Math.PI/4,-.64f,260,10)
        };
    }
    private void setGalleryView(GalleryView view){
        x=view.x();y=view.z();cameraHeight=view.elevation();heading=view.heading();
        if(focusCity!='A'||view.name().contains("outside")||
           view.name().contains("foundation")||view.name().contains("embankment"))
            cameraHeight+=vista.sample(x,y).elevation();
        if(view.name().equals("02-central-streets")){
            for(CityLayout.Road road:world.city.roadTiles()){
                if(Integer.bitCount(road.connections())<3)continue;
                double cx=road.x()*CityLayout.CELL+3.5;
                double cz=road.y()*CityLayout.CELL+3.5;
                if(Math.hypot(cx-61.5,cz-61.5)<25||!world.canWalk(cx,cz))continue;
                x=cx;y=cz;break;
            }
        }
        cameraPitch=view.pitch();visualDistance=view.distance();
        worldTimeMs=(long)(WorldDayNight.DAY_MS*view.hour()/24.0);
        menu.showRunning();
        System.out.println("GALLERY_POSE seed="+seed+" view="+view.name()+" xyz="+
            x+","+cameraHeight+","+y+" angle="+heading+" pitch="+cameraPitch+
            " hour="+view.hour());
    }


    private static LocalPlane plane(GlbMesh.Triangle t) {
        double ux=t.bx()-t.ax(), uy=t.by()-t.ay(), uz=t.bz()-t.az();
        double vx=t.cx()-t.ax(), vy=t.cy()-t.ay(), vz=t.cz()-t.az();
        double nx=uy*vz-uz*vy, ny=uz*vx-ux*vz, nz=ux*vy-uy*vx;
        double length=Math.sqrt(nx*nx+ny*ny+nz*nz);
        if(length<1e-8)return new LocalPlane(0,0,0,0);
        double dominant=Math.abs(nx)>Math.abs(ny)?nx:ny;
        if(Math.abs(nz)>Math.abs(dominant))dominant=nz;
        double normalizer=Math.copySign(length,dominant);
        nx/=normalizer;ny/=normalizer;nz/=normalizer;
        double distance=nx*t.ax()+ny*t.ay()+nz*t.az();
        return new LocalPlane((int)Math.round(nx*10000),(int)Math.round(ny*10000),
            (int)Math.round(nz*10000),(int)Math.round(distance*10000));
    }

    private static MaterialGroup materialGroup(String model,GlbMesh.Surface surface) {
        GlbMesh.AlphaMode mode=surface.alphaMode();
        // Foliage cards require cutout depth, whereas truck panes use a
        // separate back-to-front blend pass with depth writes disabled.
        if(KenneyAssetPack.isFoliageAtlas(surface.texture()))
            return new MaterialGroup(surface.texture(),GlbMesh.AlphaMode.MASK,
                KenneyAssetPack.FOLIAGE_ALPHA_CUTOFF,null,0);
        if(surface.texture()!=null&&LEGACY_ALPHA_TEXTURES.contains(surface.texture()))
            mode=GlbMesh.AlphaMode.OPAQUE;
        return new MaterialGroup(surface.texture(),mode,
            mode==GlbMesh.AlphaMode.MASK?surface.alphaCutoff():0,
            mode==GlbMesh.AlphaMode.BLEND?plane(surface.triangle()):null,
            UrbanLighting.lensType(model,surface.triangle()));
    }

    /** One uploaded mesh per material, with separate transparent pane planes. */
    private void uploadGeometry(String id,GlbMesh source,int initialCapacity){
        // Uploaded meshes also support editor-authored overlay instances.
        int capacity=initialCapacity==0?1:Math.max(2048,initialCapacity+2048);

            Map<MaterialGroup,List<GlbMesh.Surface>> groups=new LinkedHashMap<>();
            for(GlbMesh.Surface surface:source.surfaces())
                groups.computeIfAbsent(materialGroup(id,surface),k->new ArrayList<>()).add(surface);
            List<GpuModel> geometry=new ArrayList<>();
            for(var group:groups.entrySet()){
                int count=group.getValue().size()*3;
                float[] vertexData=new float[count*12];
                int cursor=0;
                MaterialGroup material=group.getKey();
                float centerX=0, centerY=0, centerZ=0;
                for(GlbMesh.Surface surface:group.getValue()){
                    GlbMesh.Triangle tri=surface.triangle();
                    int rgb=surface.texture()==null?tri.rgb():surface.tintRgb();
                    float red=((rgb>>>16)&255)/255f;
                    float green=((rgb>>>8)&255)/255f;
                    float blue=(rgb&255)/255f;
                    float[] verts={
                        tri.ax(),tri.ay(),tri.az(),surface.au(),
                        GlbMesh.gpuAtlasV(material.texture(),surface.av()),
                        tri.bx(),tri.by(),tri.bz(),surface.bu(),
                        GlbMesh.gpuAtlasV(material.texture(),surface.bv()),
                        tri.cx(),tri.cy(),tri.cz(),surface.cu(),
                        GlbMesh.gpuAtlasV(material.texture(),surface.cv())
                    };
                    float ux=tri.bx()-tri.ax(),uy=tri.by()-tri.ay(),uz=tri.bz()-tri.az();
                    float vx=tri.cx()-tri.ax(),vy=tri.cy()-tri.ay(),vz=tri.cz()-tri.az();
                    float nx=uy*vz-uz*vy,ny=uz*vx-ux*vz,nz=ux*vy-uy*vx;
                    float n=(float)Math.sqrt(nx*nx+ny*ny+nz*nz);
                    if(n>1e-7f){nx/=n;ny/=n;nz/=n;}
                    else {nx=0;ny=0;nz=0;}
                    for(int i=0;i<15;i+=5){
                        vertexData[cursor++]=verts[i];
                        vertexData[cursor++]=verts[i+1];
                        vertexData[cursor++]=verts[i+2];
                        centerX+=verts[i];centerY+=verts[i+1];centerZ+=verts[i+2];
                        vertexData[cursor++]=red;
                        vertexData[cursor++]=green;
                        vertexData[cursor++]=blue;
                        vertexData[cursor++]=material.mode()==GlbMesh.AlphaMode.OPAQUE?1:surface.opacity();
                        vertexData[cursor++]=verts[i+3];
                        vertexData[cursor++]=verts[i+4];
                        vertexData[cursor++]=nx;
                        vertexData[cursor++]=ny;
                        vertexData[cursor++]=nz;
                    }
                }
                Mesh mesh=new Mesh(Mesh.VertexDataType.VertexBufferObjectWithVAO,
                    true,count,0,VertexAttribute.Position(),VertexAttribute.ColorUnpacked(),
                    new VertexAttribute(VertexAttributes.Usage.TextureCoordinates,2,"a_texcoord"),
                    new VertexAttribute(VertexAttributes.Usage.Normal,3,"a_normal"));
                mesh.setVertices(vertexData);
                mesh.enableInstancedRendering(false,capacity,
                    new VertexAttribute(VertexAttributes.Usage.Generic,4,"a_instance"),
                    new VertexAttribute(VertexAttributes.Usage.Generic,3,"a_extra"));
                Texture texture=null;
                if(material.texture()!=null){
                    texture=materialTextures.get(material.texture());
                    if(texture==null){
                        try{
                            // Original UV atlas for GGBot; Kenney remains a separate source kit.
                            byte[] data=source.textureBytes(material.texture());
                            if(data==null)data=KenneyAssetPack.load().texture(material.texture());
                            Pixmap image=new Pixmap(data,0,data.length);
                            texture=new Texture(image);
                            image.dispose();
                            texture.setFilter(Texture.TextureFilter.Nearest,Texture.TextureFilter.Nearest);
                            texture.setWrap(Texture.TextureWrap.Repeat,Texture.TextureWrap.Repeat);
                            materialTextures.put(material.texture(),texture);
                        }catch(Exception ex){
                            throw new IllegalStateException("Missing licensed source texture "+
                                material.texture()+" for "+id,ex);
                        }
                    }
                }
                geometry.add(new GpuModel(mesh,count,capacity,texture,material,
                    centerX/count,centerY/count,centerZ/count));
            }
            models.put(id,List.copyOf(geometry));
    }
    @Override public void create() {
        if(Gdx.gl30==null)throw new IllegalStateException("GPU client requires OpenGL 3.3 instancing");
        world=gameplay==null?new World(seed,layoutVersion):gameplay.gpuWorld();
        // Same seed and continent city anchors as the authoritative world
        // blueprint. Outside-city surfaces are visible, not yet walkable.
        ContinentVista continental=new ContinentVista(world,focusCity);
        vista=continental;
        try{scene=new UrbanScene(world,continental.scenery());}
        catch(Exception ex){throw new IllegalStateException("Kenney source pack unavailable",ex);}
        var selectedWorld=editorMode?editorWorld:gameplay==null?null:gameplay.gpuEditorWorld();
        if(editorMode||gameplay!=null&&(!gameplay.gpuUsesHostWater()||selectedWorld!=null)){
            try{editorProject=new MaleficEditorProject(world,selectedWorld);}
            catch(java.io.IOException failed){
                throw new IllegalStateException("Cannot load authored scene layer",failed);
            }
            if (editorSmoke && (editorSmokeEvidence == null || !editorProject.placements().isEmpty()
                    || !editorProject.waterDocument().placements().isEmpty())) {
                throw new IllegalStateException("Editor smoke must start with a fresh geometry and water document");
            }
        }
        terrain=new GpuContinentTerrain(continental);
        veil.VeilOcean seaModel=new veil.VeilOcean(world,continental);
        coastalSource=seaModel;
        ocean=new GpuOcean(seaModel,continental);
        if(gameplay!=null&&gameplay.gpuUsesHostWater()){
            // Host snapshot is authoritative even with a local editor project.
            var host=gameplay.gpuAuthoredWater();
            if(host!=null){
                if(!host.level().equals("seed-"+seed))
                    throw new IllegalStateException("Wrong-world host water at GPU creation");
                ocean.syncAuthored(host);
            }
        }else if(editorProject!=null)ocean.syncAuthored(editorProject.waterDocument());
        lighting=scene.lighting();
        roofExposure=new GpuRoofExposure(scene);
        if(playSmoke&&weatherMaterialProof)chooseWeatherSceneRoads();
        shader=new ShaderProgram(VERTEX_SHADER,FRAGMENT_SHADER);
        if(!shader.isCompiled())throw new IllegalStateException("PSX GPU shader failed: "+shader.getLog());
        // Mesh geometry is uploaded only once per source-material pair. A
        // typical Kenney wall has two textures; each material keeps one actual
        // GL30 instanced draw for all its visible wall placements.
        for(UrbanInstanceBatches.Batch batch:scene.batches().all())
            uploadGeometry(batch.modelId(),batch.mesh(),batch.count());
        if(gameplay!=null){
            for(var entry:gameplay.gpuDynamicMeshes().entrySet())
                if(!models.containsKey(entry.getKey()))
                    uploadGeometry(entry.getKey(),entry.getValue(),512);
        }
        renderWidth=GpuScreenLayout.width(
            Gdx.graphics.getWidth(),Gdx.graphics.getHeight());
        camera=new PerspectiveCamera(72,renderWidth,HEIGHT);
        camera.near=0.08f;camera.far=300f;
        weaponCamera=new PerspectiveCamera(54,renderWidth,HEIGHT);
        weaponCamera.near=.04f;
        weaponCamera.far=5f;
        framebuffer=new FrameBuffer(Pixmap.Format.RGBA8888,renderWidth,HEIGHT,true);
        sprites=new SpriteBatch();
        Pixmap weatherDot=new Pixmap(1,1,Pixmap.Format.RGBA8888);
        weatherDot.setColor(1,1,1,1);weatherDot.fill();
        weatherPixel=new Texture(weatherDot);weatherDot.dispose();
        font=new BitmapFont();
        font.getData().setScale(1.16f);
        skybox=new GpuSkybox();
        menu=new PsxHorrorMenu(smoke||gallery||gameplay!=null||editorMode);
        font.dispose();
        font=menu.font();
        Gdx.gl.glDisable(GL20.GL_CULL_FACE);
        galleryViews=focusCity=='A'?GALLERY:generatedCityViews();
        clientSettings(clientSettings);
        if(menuBackdrop){
            menu.showRunning();
            x=68;y=68;heading=.3;cameraPitch=-.42;cameraHeight=30;
            visualDistance=Math.max(145,clientSettings.distance);
        }
        if(gallery)setGalleryView(galleryViews[0]);
        if(gallery&&Boolean.getBoolean("veil.gpu.oceanBenchmark")){
            // Use an actual seeded ocean parcel directly under the camera.
            // A city-overhead pose can submit water triangles that are wholly
            // out of view, concealing a broken water shader.
            double cx=continental.cityCenterX(focusCity);
            double cz=continental.cityCenterZ(focusCity);
            var parcels=seaModel.sourceSeaParcels(cx-180,cz-180,cx+180,cz+180);
            // Choose a true wet/dry border, not an arbitrary offshore parcel,
            // so one fixed camera observes both ocean and a source-dry control.
            var shore=parcels.stream().filter(p->{
                double mx=p.west()+p.size()*.5,mz=p.north()+p.size()*.5;
                return seaModel.shorelineDistance(p,p.west()+.001,mz)<.2||
                    seaModel.shorelineDistance(p,p.west()+p.size()-.001,mz)<.2||
                    seaModel.shorelineDistance(p,mx,p.north()+.001)<.2||
                    seaModel.shorelineDistance(p,mx,p.north()+p.size()-.001)<.2;
            }).toList();
            var nearest=shore.stream().min(java.util.Comparator.comparingDouble(parcel->
                Math.hypot(parcel.west()+parcel.size()*.5-cx,
                           parcel.north()+parcel.size()*.5-cz)))
                .orElseThrow(()->new IllegalStateException(
                    "Coastal benchmark has no real wet/dry source border"));
            x=nearest.west()+nearest.size()*.5;
            y=nearest.north()+nearest.size()*.5;
            cameraHeight=26;cameraPitch=-1.52;heading=.32;
            visualDistance=Math.max(180,visualDistance);
            System.out.println("OCEAN_BENCHMARK_CAMERA world="+x+","+y+
                " source=authoritative-wet-parcel");
        }
        if(gameplay!=null){
            buildGameplayMaps();
            gameplayMenu=new GpuOverlayMenu(menu,gameplay,clientSettings,audioBus,
                ()->{
                    if(onReturnMain==null)Gdx.app.exit();
                    else Gdx.app.postRunnable(onReturnMain);
                },()->clientSettings(clientSettings));
            gameplay.gpuSceneReady();
        }
        if(editorMode){
            x=61.5;y=61.5;cameraHeight=8;heading=.45;cameraPitch=-.95;
            if(editorSmoke)editorTestHistory=new EditorHistory<>(editorProject,80);
            else{
                editorDock=new MaleficEditorDock(editorProject,
                    ()->{
                        double wx=x+Math.cos(heading)*5,wz=y+Math.sin(heading)*5;
                        return new MaleficEditorDock.View(x,y,heading,
                            Math.max(0,vista.sample(wx,wz).elevation()+.25));
                    });
                editorDock.open();
            }
        }
        System.out.println("GPU_KENNEY_READY seed="+seed+" placedTiles="+
            scene.instances().size()+" sourceMeshes="+models.size()+" resolution="+renderWidth+"x"+HEIGHT);
    }

    /** Expand/crop only the inexpensive offscreen color target on resize.
     * World VBOs, materials, authoritative simulation and menu hitboxes stay. */
    @Override public void resize(int width,int height){
        int next=GpuScreenLayout.width(width,height);
        if(next==renderWidth&&framebuffer!=null)return;
        renderWidth=next;
        if(camera!=null){
            camera.viewportWidth=renderWidth;
            camera.viewportHeight=HEIGHT;
            camera.update();
        }
        if(framebuffer!=null){
            framebuffer.dispose();
            framebuffer=new FrameBuffer(Pixmap.Format.RGBA8888,renderWidth,HEIGHT,true);
        }
        System.out.println("GPU_WIDESCREEN_VIEWPORT screen="+width+"x"+height+
            " frame="+renderWidth+"x"+HEIGHT+" ui=left");
    }
    public int frameWidth(){return renderWidth;}

    private static int mapColor(ContinentLayout.Biome biome){
        return switch(biome){
            case WATER -> 0x25436Bff;
            case BEACH -> 0xAA956Cff;
            case PLAINS -> 0x638C4Eff;
            case FOREST -> 0x265A3Cff;
            case HILLS -> 0x79795Bff;
            case MOUNTAINS -> 0x88898Aff;
            case MARSH -> 0x516B5Bff;
        };
    }
    /** Both maps are actual generated cell masks from the same World as combat. */
    private void buildGameplayMaps(){
        Pixmap city=new Pixmap(World.SIZE,World.SIZE,Pixmap.Format.RGBA8888);
        for(int iz=0;iz<World.SIZE;iz++)for(int ix=0;ix<World.SIZE;ix++){
            CityLayout.Category category=world.city.categoryAt(ix,iz);
            int rgba=world.city.road(ix/CityLayout.CELL,iz/CityLayout.CELL)?
                0xC4BCA5ff:switch(category){
                    case HAZARD -> 0x76515Aff;
                    case RESOURCE -> 0x9A8A56ff;
                    case SAFE -> 0x567868ff;
                    case OPEN -> 0x77776Aff;
                };
            city.drawPixel(ix,World.SIZE-1-iz,rgba);
        }
        cityMapTexture=new Texture(city);city.dispose();
        cityMapTexture.setFilter(Texture.TextureFilter.Nearest,Texture.TextureFilter.Nearest);
        Pixmap continent=new Pixmap(ContinentLayout.SIZE,ContinentLayout.SIZE,
            Pixmap.Format.RGBA8888);
        ContinentLayout map=world.continent();
        for(int iz=0;iz<ContinentLayout.SIZE;iz++)
            for(int ix=0;ix<ContinentLayout.SIZE;ix++){
                int rgba=mapColor(map.biome(ix,iz));
                if(map.cityAt(ix,iz)!='\0')rgba=0x978B78ff;
                if(map.road(ix,iz))rgba=0xC5BCACff;
                continent.drawPixel(ix,ContinentLayout.SIZE-1-iz,rgba);
            }
        continentMapTexture=new Texture(continent);continent.dispose();
        continentMapTexture.setFilter(Texture.TextureFilter.Nearest,Texture.TextureFilter.Nearest);
    }
    private static final int[][] LIVE_BINDINGS={
        {Input.Keys.W,KeyEvent.VK_W},{Input.Keys.S,KeyEvent.VK_S},
        {Input.Keys.A,KeyEvent.VK_A},{Input.Keys.D,KeyEvent.VK_D},
        {Input.Keys.UP,KeyEvent.VK_UP},{Input.Keys.DOWN,KeyEvent.VK_DOWN},
        {Input.Keys.LEFT,KeyEvent.VK_LEFT},{Input.Keys.RIGHT,KeyEvent.VK_RIGHT},
        {Input.Keys.SHIFT_LEFT,KeyEvent.VK_SHIFT},{Input.Keys.C,KeyEvent.VK_C},
        {Input.Keys.SPACE,KeyEvent.VK_SPACE},{Input.Keys.E,KeyEvent.VK_E},
        {Input.Keys.Q,KeyEvent.VK_Q},{Input.Keys.R,KeyEvent.VK_R},
        {Input.Keys.CONTROL_LEFT,KeyEvent.VK_CONTROL},{Input.Keys.F,KeyEvent.VK_F},{Input.Keys.T,KeyEvent.VK_T},
        {Input.Keys.V,KeyEvent.VK_V},{Input.Keys.B,KeyEvent.VK_B},
        {Input.Keys.H,KeyEvent.VK_H},{Input.Keys.G,KeyEvent.VK_G},
        {Input.Keys.L,KeyEvent.VK_L},{Input.Keys.PERIOD,KeyEvent.VK_PERIOD},
                {Input.Keys.X,KeyEvent.VK_X},
        {Input.Keys.Z,KeyEvent.VK_Z},{Input.Keys.Y,KeyEvent.VK_Y},
        {Input.Keys.I,KeyEvent.VK_I},{Input.Keys.K,KeyEvent.VK_K},
        // J/O open in-world crafting/crew menus, never legacy Swing popups.
        {Input.Keys.P,KeyEvent.VK_P},{Input.Keys.U,KeyEvent.VK_U},
        {Input.Keys.M,KeyEvent.VK_M},{Input.Keys.N,KeyEvent.VK_N},
        {Input.Keys.F9,KeyEvent.VK_F9},
        {Input.Keys.NUM_1,KeyEvent.VK_1},{Input.Keys.NUM_2,KeyEvent.VK_2},
        {Input.Keys.NUM_3,KeyEvent.VK_3},{Input.Keys.ENTER,KeyEvent.VK_ENTER}
    };
    /** Only input adapters live here: movement, shooting, skills, factions,
     * cargo, crafting and host transactions remain in MaleficVeil. */
    private void liveControls(){
        if(gameplayMenu.active()&&Gdx.input.isKeyJustPressed(Input.Keys.J))
            gameplayMenu.openCraft();
        else if(gameplayMenu.active()&&Gdx.input.isKeyJustPressed(Input.Keys.F2))
            gameplayMenu.openBook();
        else if(gameplayMenu.active()&&Gdx.input.isKeyJustPressed(Input.Keys.O))
            gameplayMenu.openCrew();
        boolean active=gameplayMenu.input();
        MaleficVeil.GpuFrame observed=gameplay.gpuFrame();
        if(observed!=null&&audioBus!=null){
            // Coarse wall-density acoustics are derived from real collision
            // geometry at most four times per second, not 16 ray sweeps per
            // rendered frame. Large movements cause an immediate resample.
            float audioDelta=Gdx.graphics.getDeltaTime();
            acousticCheckIn-=Math.min(.1f,Math.max(0f,audioDelta));
            if(acousticCache==null||acousticCheckIn<=0||
                Math.hypot(observed.x()-lastAcousticX,
                           observed.z()-lastAcousticZ)>2.5){
                acousticCache=GpuAcousticSpace.inspect(gameplay.gpuWorld(),
                    observed.x(),observed.z());
                lastAcousticX=observed.x();lastAcousticZ=observed.z();
                acousticCheckIn=.25f;
            }
            audioBus.acoustics(acousticCache,audioDelta);
            // A mouse press is a request, not a confirmed shot. Read the
            // immutable authoritative state for real firing/reload events.
            var state=observed.arsenalState();
            if(state!=null){
                var event=audioEvents.accept(state.selected(),state.action(),state.actionAt());
                switch(event.kind()){
                    case PRIMARY -> audioBus.shoot(event.weapon());
                    case ALTERNATE -> audioBus.alternate(event.weapon());
                    case CHARGE -> audioBus.charge(event.weapon());
                    case RELOAD -> audioBus.reload(event.weapon());
                    case EQUIP -> audioBus.equip(event.weapon());
                    case NONE -> {}
                }
            }
            for(var cue:worldAudioEvents.accept(observed.health(),observed.cash(),
                    observed.dead(),observed.inventory(),observed.inventoryItems(),
                    observed.notice()))audioBus.worldCue(cue);
            // The host already publishes these effect IDs for rendering.
            // Never infer impacts from local fire requests or projectile motion.
            for(var effect:combatAudioEvents.accept(observed.combatEffects())){
                double range=Math.hypot(effect.x()-observed.x(),effect.y()-observed.z());
                boolean clear=range<36&&gameplay.gpuWorld().lineClear(
                    observed.x(),observed.z(),effect.x(),effect.y());
                audioBus.impact(effect,observed.x(),observed.z(),observed.yaw(),clear);
            }
            boolean danger=false;
            double fireDistance=Double.POSITIVE_INFINITY;
            for(var instance:observed.dynamic()){
                double distance=Math.hypot(instance.x()-observed.x(),
                    instance.y()-observed.z());
                if(PsxCharacterMeshes.isEnemy(instance.model())&&distance<16)
                    danger=true;
                else if(instance.model().equals("device-field-fire"))
                    fireDistance=Math.min(fireDistance,distance);
            }
            audioBus.situation(danger,observed.health()<=25,
                fireDistance,Gdx.graphics.getDeltaTime());
            // Only live, host-confirmed facilities, fuelled driven cars and
            // thrown equipment can have an industrial or deployment sound.
            var industryMix=GpuIndustryAudioPlanner.plan(observed.x(),observed.z(),
                observed.yaw(),observed.audioMachines());
            var visibility=GpuSpatialOcclusionGate.from(gameplay.gpuWorld());
            audioBus.industry(spatialAudio.industry(industryMix,
                observed.x(),observed.z(),visibility,audioDelta),audioDelta);
            // Live pitch, engine occupancy and cues use host-published
            // speed, fuel, driver and HP. Never infer throttle from keys.
            var hostVehicleMix=vehicleDynamics.accept(observed.audioVehicles(),
                observed.x(),observed.z(),observed.yaw(),audioDelta);
            audioBus.vehicle(spatialAudio.vehicle(hostVehicleMix,
                observed.x(),observed.z(),visibility,audioDelta));
            audioBus.biome(GpuBiomeAudioPlanner.at(gameplay.gpuWorld(),
                    observed.x(),observed.z(),observed.hour()),
                Gdx.graphics.getDeltaTime());
            for(var event:deployableAudioEvents.accept(
                    observed.audioFields(),observed.audioBursts())){
                double dist=Math.hypot(event.x()-observed.x(),event.y()-observed.z());
                boolean line=dist<=32&&gameplay.gpuWorld().lineClear(
                    observed.x(),observed.z(),event.x(),event.y());
                audioBus.deployable(event,observed.x(),observed.z(),
                    observed.yaw(),line);
            }
            audioBus.weather(observed.weatherPreset(),observed.rain(),
                observed.snow(),observed.flash(),audioDelta);
            // Delayed short reflections run on this same render thread.
            audioBus.audioFrame(audioDelta);
        }
        for(int[] binding:LIVE_BINDINGS){
            boolean pressed=active&&(Gdx.input.isKeyPressed(binding[0]) ||
                binding[1]==KeyEvent.VK_CONTROL&&Gdx.input.isKeyPressed(Input.Keys.CONTROL_RIGHT));
            boolean wasDown=liveHeld.contains(binding[1]);
            if(pressed!=wasDown){
                if(pressed)liveHeld.add(binding[1]);else liveHeld.remove(binding[1]);
                gameplay.gpuKey(binding[1],pressed);
            }
        }
        // A single transition updates host-side held fire; the host's existing
        // 66ms firing loop implements charging, continuous fire and cooldown.
        // Opening a menu immediately releases both buttons.
        boolean primary=active&&Gdx.input.isButtonPressed(Input.Buttons.LEFT);
        boolean alternate=active&&Gdx.input.isButtonPressed(Input.Buttons.RIGHT);
        if(primary!=gpuPrimaryFireHeld||alternate!=gpuAlternateFireHeld){
            gpuPrimaryFireHeld=primary;gpuAlternateFireHeld=alternate;
            gameplay.gpuHoldFire(primary,alternate);
        }
        if(!active){
            Gdx.input.setCursorCatched(false);
            return;
        }
        if(!Gdx.input.isCursorCatched()){
            Gdx.input.setCursorCatched(true);
            Gdx.input.getDeltaX();Gdx.input.getDeltaY();
        }else{
            gameplay.gpuLook(Gdx.input.getDeltaX()*
                clientSettings.sensitivity/100.0,
                Gdx.input.getDeltaY()*clientSettings.sensitivity/100.0*
                (clientSettings.invertY?-1:1));
        }
        if(Gdx.input.isButtonJustPressed(Input.Buttons.LEFT)){
            MaleficVeil.GpuFrame before=gameplay.gpuFrame();
            gameplay.gpuFire(false); // First request; held loop continues at the host.
            if(audioBus!=null&&before!=null&&before.arsenalState()!=null){
                var state=before.arsenalState();
                // Explicit dry-fire feedback is permitted for known empty clips;
                // cooldown/charge/reload rejections do NOT fake a gunshot.
                if(state.clip()[before.weapon()]<=0&&state.reloadRemaining()<=0)
                    audioBus.empty();
            }
        }
        if(Gdx.input.isButtonJustPressed(Input.Buttons.RIGHT)){
            gameplay.gpuFire(true); // Existing arsenal alternate fire, not a local approximation.
        }
        MaleficVeil.GpuFrame frame=gameplay.gpuFrame();
        if(frame!=null){
            if(!Double.isNaN(audioLastStepX)){
                double movement=Math.hypot(frame.x()-audioLastStepX,frame.z()-audioLastStepZ);
                if(movement>3)audioStepDistance=0; // teleport/network correction
                else if(movement>0){
                    audioStepDistance+=movement;
                    if(audioStepDistance>=1.6){
                        if(audioBus!=null)audioBus.step(GpuFootstepSurface.classify(
                            gameplay.gpuWorld(),frame.x(),frame.z(),
                            frame.snow(),frame.rain()));
                        audioStepDistance%=1.6;
                    }
                }
            }
            audioLastStepX=frame.x();audioLastStepZ=frame.z();
            x=frame.x();y=frame.z();heading=frame.yaw();
            cameraPitch=frame.pitch();cameraHeight=1.65+frame.footElevation();
            worldTimeMs=(long)(WorldDayNight.DAY_MS*frame.hour()/24.0);
        }
    }
    /** Every gameplay panel uses original heyheythere fog-theme source widgets.
     * The data still comes only from the authoritative host snapshot. */
    private void drawHudVital(String label,int value,float top){
        font.draw(sprites,label,17,top);
        font.draw(sprites,Integer.toString(value),74,top,27,Align.right,false);
        menu.progress(sprites,111,top-12,51,value/100f);
    }
    private void drawHudTooltip(String text,float bottom){
        hudText.setText(font,text);
        float width=Math.min(renderWidth-32,Math.max(112,hudText.width+24));
        float left=(renderWidth-width)/2;
        menu.tooltip(sprites,left,bottom,width,26);
        font.draw(sprites,text,left+10,bottom+18,0,text.length(),width-20,
            Align.center,false,"...");
    }
    private void drawLiveHud(MaleficVeil.GpuFrame frame){
        boolean driving=frame.driverEye()!=null;
        boolean panelOpen=frame.inventory()||frame.skills()||frame.arsenalMenu()||
            frame.map()||frame.continent()||frame.dead();
        if(!frame.arsenalMenu()){
            menu.panel(sprites,8,336,163,56);
            drawHudVital("HEALTH",frame.health(),383);
            drawHudVital("SANITY",frame.sanity(),367);
            drawHudVital("STAMINA",(int)frame.sprintEnergy(),351);
        }
        if(!panelOpen){
            if(driving){
                var truck=frame.drivingHud();
                if(truck!=null){
                    float left=renderWidth-158;
                    menu.panel(sprites,left,336,150,56);
                    font.draw(sprites,truck.loaded()?"CARGO LOADED":"CARGO EMPTY",left+9,383);
                    long kmh=Math.round(Math.abs(truck.speed())*3.6);
                    font.draw(sprites,kmh+" km/h",left+9,367);
                    font.draw(sprites,"FUEL "+Math.round(truck.fuel())+"%",left+9,351);
                }
            }else{
                float left=renderWidth-266;
                var arsenal=frame.arsenalState();
                String rounds=arsenal==null?"--/--":
                    arsenal.clip()[frame.weapon()]+"/"+arsenal.reserve()[frame.weapon()];
                String[] abilities={gameplay.gpuFieldStatus(),frame.primaryAbility(),frame.passiveAbility(),
                    frame.secondaryAbility(),frame.movementCue()};
                int extra=0;
                for(String text:abilities)if(!text.isEmpty())extra+=16;
                menu.panel(sprites,left,352-extra,258,40+extra);
                String weapon=ArsenalCatalog.get(frame.weapon()).name().toUpperCase(Locale.ROOT);
                font.draw(sprites,weapon,left+9,383);
                font.draw(sprites,rounds,left+9,383,240,Align.right,false);
                font.draw(sprites,"MED "+frame.medkits()+"  CASH "+frame.cash()+
                    "  SCRAP "+frame.scrap(),left+9,367);
                int abilityY=351;
                for(String text:abilities)if(!text.isEmpty()){
                    font.draw(sprites,text,left+9,abilityY);
                    abilityY-=16;
                }
                menu.marker(sprites,renderWidth/2f-4,HEIGHT/2f-4);
                if(!frame.interactPrompt().isBlank())
                    drawHudTooltip(frame.interactPrompt(),HEIGHT/2f-39);
            }
        }
        if(!frame.notice().isBlank())drawHudTooltip(frame.notice(),HEIGHT-93);
        if(!frame.connected()){
            menu.frame(sprites,178,HEIGHT/2f+13,285,39);
            font.draw(sprites,"HOST CONNECTION LOST",194,HEIGHT/2f+38);
        }
        if(frame.dead()){
            menu.frame(sprites,90,HEIGHT/2f-36,460,87);
            font.draw(sprites,"YOU HAVE FALLEN",118,HEIGHT/2f+20);
            font.draw(sprites,"1/2/3 RESPAWN  ENTER DEPLOY",115,HEIGHT/2f-7);
        }
        if(frame.inventory()){
            menu.frame(sprites,renderWidth-248,61,241,285);
            font.draw(sprites,"INVENTORY  I CLOSE",renderWidth-231,HEIGHT-77);
            menu.separator(sprites,renderWidth-229,HEIGHT-88,201);
            int row=0;
            for(var item:frame.inventoryItems().entrySet()){
                if(row>=11)break;
                float top=HEIGHT-117-row*21;
                menu.slot(sprites,renderWidth-230,top-5,20,row==0);
                font.draw(sprites,item.getKey()+" x"+item.getValue(),
                    renderWidth-205,top+10);
                row++;
            }
            if(row==0)font.draw(sprites,"EMPTY",renderWidth-226,HEIGHT-115);
        }else if(frame.skills()){
            menu.frame(sprites,renderWidth-311,69,304,277);
            font.draw(sprites,"CHARACTER / SKILLS",renderWidth-294,HEIGHT-77);
            menu.separator(sprites,renderWidth-294,HEIGHT-88,275);
            int row=0;
            for(String line:frame.skillStats()){
                if(row>=11)break;
                font.draw(sprites,line,renderWidth-294,HEIGHT-111-row*20);
                row++;
            }
        }
        if(frame.arsenalMenu()){
            menu.frame(sprites,39,33,560,316);
            var player=frame.arsenalState();
            String faction=player==null||player.faction()<0?"UNENROLLED":
                ArsenalCatalog.FACTIONS[player.faction()];
            font.draw(sprites,"ARSENAL / "+faction+" / BENCH "+(player==null?0:player.benchTier()),
                53,325);
            int first=(frame.arsenalChoice()/9)*9;
            for(int i=first;i<Math.min(32,first+9);i++){
                var weapon=ArsenalCatalog.get(i);
                boolean owned=player!=null&&(player.owned()&(1L<<i))!=0;
                String label=(i==frame.arsenalChoice()?"> ":"  ")+
                    weapon.name()+" / "+(weapon.mapSpawn()?"SCAVENGED":
                        weapon.faction()==(player==null?-1:player.faction())?
                        "T"+weapon.tier()+" OWN FACTION":"FOREIGN")+
                    (owned?" [OWNED]":"");
                font.draw(sprites,label,57,294-(i-first)*25);
            }
            var current=ArsenalCatalog.get(frame.arsenalChoice());
            font.draw(sprites,"PRIMARY "+current.primary().kind()+" / ALT "+current.alternate().kind(),
                53,63);
            font.draw(sprites,"UP/DOWN CHOOSE  ENTER MAKE  E EQUIP  U BENCH  K CLOSE",53,47);
        }
        if(frame.map()||frame.continent()){
            Texture source=frame.map()?cityMapTexture:continentMapTexture;
            if(source==null)throw new IllegalStateException("Missing authoritative GPU map");
            float left=renderWidth-285,base=52;
            menu.frame(sprites,left-7,base-12,278,305);
            font.draw(sprites,frame.map()?"CITY MAP  M CLOSE":"CONTINENT  N CLOSE",
                left+3,base+281);
            // Seed-generated map images remain gameplay data, inside a sourced
            // nine-slice frame. The position uses the original mark_you sprite.
            sprites.draw(source,left,base,255,255,0,0,
                source.getWidth(),source.getHeight(),false,true);
            float markerX=frame.map()?
                (float)(frame.x()/World.SIZE*255):
                (float)((world.parcelX(frame.x())+.5)/ContinentLayout.SIZE*255);
            float markerY=frame.map()?
                (float)((World.SIZE-frame.z())/World.SIZE*255):
                (float)((ContinentLayout.SIZE-world.parcelY(frame.z())-.5)/
                    ContinentLayout.SIZE*255);
            if(markerX>=0&&markerX<=255&&markerY>=0&&markerY<=255)
                menu.marker(sprites,left+markerX-5,base+markerY-5);
        }
        if(controlHelpVisible&&!panelOpen){
            float width=driving?348:485;
            float left=(renderWidth-width)/2;
            menu.panel(sprites,left,8,width,driving?27:45);
            if(driving){
                font.draw(sprites,"WASD DRIVE   MOUSE LOOK   Q EXIT   F1 HIDE",left+10,26);
            }else{
                font.draw(sprites,"WASD MOVE   MOUSE LOOK / FIRE   R RELOAD   E USE",left+10,44);
                font.draw(sprites,"Z FIELD   Y THROW   I INVENTORY   F11 MENU   F1 HIDE",left+10,27);
            }
        }
    }
    /** The equipped weapon has its own projection and depth buffer range. */
    private void renderLiveWeapon(MaleficVeil.GpuFrame frame){
        if(frame.dead()||frame.driverEye()!=null||!menu.running()||
           (gameplayMenu!=null&&!gameplayMenu.active()))return;
        int weapon=frame.weapon();
        var state=frame.arsenalState();
        int action=state==null?0:state.action();
        long actionAt=state==null?0:state.actionAt();
        long now=System.nanoTime()/1_000_000;
        if(lastWeapon!=weapon||lastWeaponAction!=action||lastWeaponActionAt!=actionAt){
            lastWeapon=weapon;
            lastWeaponAction=action;
            lastWeaponActionAt=actionAt;
            weaponMotionStart=now;
        }
        var definition=ArsenalCatalog.get(weapon);
        long age=action==3?definition.reloadMs()-state.reloadRemaining():now-weaponMotionStart;
        var motion=ArsenalMeshes.motion(weapon,action,age);
        RigidGlb source=ArsenalMeshes.authored(weapon);
        var parts=source.parts();
        float[][] transforms=source.transforms(motion.clip(),motion.progress());
        float[] bounds=source.rest().bounds();
        float scale=Math.min(1.6f,.92f/Math.max(.25f,bounds[5]-bounds[2]));
        weaponCamera.viewportWidth=renderWidth;
        weaponCamera.update();
        weaponPlacement.setToTranslation(.28f,-.24f-bounds[4]*scale*.35f,
            -.55f+bounds[2]*scale).rotate(Vector3.Y,104).scale(scale,scale,scale);

        // Keep front/back occlusion within the weapon when the world is close.
        Gdx.gl.glEnable(GL20.GL_DEPTH_TEST);
        Gdx.gl.glDepthMask(true);
        Gdx.gl.glClear(GL20.GL_DEPTH_BUFFER_BIT);
        shader.bind();
        shader.setUniformi("u_viewModel",1);
        for(int part=0;part<parts.size();part++){
            String key="held:"+definition.id()+":"+part;
            if(!models.containsKey(key))uploadGeometry(key,parts.get(part),0);
            posedWeaponPart.set(weaponPlacement).mul(weaponPart.set(transforms[part]));
            weaponProjection.set(weaponCamera.combined).mul(posedWeaponPart);
            shader.setUniformMatrix("u_projView",weaponProjection);
            shader.setUniformMatrix("u_viewModelNormal",weaponNormal.set(posedWeaponPart).inv().transpose());
            for(GpuModel component:models.get(key))renderMaterial(component,heldPose,0,7);
        }
        shader.setUniformi("u_viewModel",0);
    }
    /** Editor models are real licensed GLBs from the shared GPU source loader. */
    private void ensureAuthoringModel(String id){
        if(models.containsKey(id))return;
        if(!editorProject.modelIds().contains(id))
            throw new IllegalStateException("Unapproved editor source model "+id);
        try{
            GlbMesh mesh;
            if(CityEditorParts.find(id)!=null)
                mesh=CityEditorParts.mesh(id);
            else if(CityFurniturePack.contains(id))
                mesh=CityFurniturePack.model(id);
            else if(KenneyAssetPack.load().modelNames().contains(id+".glb"))
                mesh=GlbMesh.asset(id);
            else mesh=GGBotCarPack.required().model(id);
            uploadGeometry(id,mesh,2048);
        }catch(Exception failure){
            throw new IllegalStateException("Cannot upload editor model "+id,failure);
        }
    }
    private void verifyEditorCityPilots(){
        var empty=editorProject.snapshot();
        editorTestHistory.execute(()->editorProject.addPilot(CityEditorPilot.Kind.SHOP,0,0));
        editorTestHistory.execute(()->editorProject.addPilot(CityEditorPilot.Kind.WAREHOUSE,9,0));
        var block=editorProject.snapshot();
        int shopSize=CityEditorPilot.build(CityEditorPilot.Kind.SHOP).placements().size();
        int warehouseSize=CityEditorPilot.build(CityEditorPilot.Kind.WAREHOUSE).placements().size();
        if(block.placements().size()!=shopSize+warehouseSize||
           !editorTestHistory.undo()||editorProject.placements().size()!=shopSize||
           !editorTestHistory.redo()||!editorProject.snapshot().equals(block))
            throw new IllegalStateException("City A assembly undo/redo did not round trip");
        try{
            editorProject.save();
            var reopened=new MaleficEditorProject(world);
            if(!reopened.snapshot().equals(block))
                throw new IllegalStateException("City A assembly save/reopen did not round trip");
            var first=block.placements().get(0);
            try{
                reopened.transform(first.id(),first.x()+.12,first.z(),first.yaw(),first.scale(),first.elevation());
                throw new IllegalStateException("Off-grid edit was accepted");
            }catch(IllegalArgumentException expected){
                if(!reopened.snapshot().equals(block))
                    throw new IllegalStateException("Invalid snap changed the scene",expected);
            }
            try{
                reopened.addPilot(CityEditorPilot.Kind.SHOP,0,0);
                throw new IllegalStateException("Occupied snap socket was accepted");
            }catch(IllegalArgumentException expected){
                if(!reopened.snapshot().equals(block))
                    throw new IllegalStateException("Invalid assembly partially changed the scene",expected);
            }
            reopened.transform(first.id(),first.x()-3,first.z(),first.yaw(),first.scale(),first.elevation());
            reopened.save();
            editorProject.load();
            if(!editorProject.snapshot().equals(reopened.snapshot()))
                throw new IllegalStateException("Re-edited City A assembly did not persist");
            editorProject.restore(empty);
            editorTestHistory=new EditorHistory<>(editorProject,80);
            System.out.println("PASS EDITOR_CITY_PILOT_ROUNDTRIP shop="+shopSize+
                " warehouse="+warehouseSize+" offGridAndOccupiedRejected=true");
        }catch(java.io.IOException failure){
            throw new IllegalStateException("City A assembly round trip failed",failure);
        }
    }

    /** Ctrl+click projects real authored positions through THIS OpenGL camera. */
    private void editorPick(){
        if(editorDock==null||editorProject==null)return;
        if(!Gdx.input.isKeyPressed(Input.Keys.CONTROL_LEFT)||
           !Gdx.input.isButtonJustPressed(Input.Buttons.LEFT))return;
        float mouseX=GpuScreenLayout.pointerX(
            Gdx.input.getX(),Gdx.graphics.getWidth(),renderWidth);
        float mouseY=GpuScreenLayout.pointerY(Gdx.input.getY(),Gdx.graphics.getHeight());
        MaleficEditorProject.Placement best=null;
        float bestPixels=22f*22f;
        for(MaleficEditorProject.Placement item:editorProject.placements()){
            Vector3 point=camera.project(new Vector3((float)item.x(),
                (float)(item.elevation()+.7),(float)item.z()),0,0,renderWidth,HEIGHT);
            if(point.z<0||point.z>1)continue;
            float dx=point.x-mouseX,dy=point.y-mouseY;
            float score=dx*dx+dy*dy;
            if(score<bestPixels){best=item;bestPixels=score;}
        }
        if(best!=null)editorDock.select(best.id());
    }
    private void editorControls(){
        control(); // Same physical OpenGL camera used for every gallery view.
        if(Gdx.input.isKeyPressed(Input.Keys.SPACE))
            cameraHeight=Math.min(150,cameraHeight+Gdx.graphics.getDeltaTime()*12);
        if(Gdx.input.isKeyPressed(Input.Keys.CONTROL_LEFT))
            cameraHeight=Math.max(.3,cameraHeight-Gdx.graphics.getDeltaTime()*12);
        if(editorDock!=null&&Gdx.input.isKeyJustPressed(Input.Keys.F11))
            editorDock.focus();
        editorPick();
    }
    private void control() {
        PsxHorrorMenu.Settings actions=new PsxHorrorMenu.Settings(){
            public void changeView(int delta){
                visualDistance=Math.max(45,Math.min(240,visualDistance+delta*3));
            }
            public void changeLights(int delta){
                maxLights=Math.max(0,Math.min(8,maxLights+delta));
            }
            public void changeTimeSpeed(int direction){
                int[] speeds={0,1,2,4,8};
                int index=1;
                for(int i=0;i<speeds.length;i++)if(speeds[i]==timeSpeed)index=i;
                timeSpeed=speeds[Math.max(0,Math.min(speeds.length-1,index+direction))];
            }
        };
        if(!menu.input(actions)){
            Gdx.input.setCursorCatched(false);
            return;
        }
        if(!Gdx.input.isCursorCatched()){
            Gdx.input.setCursorCatched(true);
            Gdx.input.getDeltaX();Gdx.input.getDeltaY();
        }else{
            heading+=Math.max(-120,Math.min(120,Gdx.input.getDeltaX()))*.0036;
            cameraPitch=Math.max(-1.52,Math.min(1.52,
                cameraPitch-Math.max(-120,Math.min(120,Gdx.input.getDeltaY()))*.0036));
        }
        float dt=Math.min(.04f,Math.max(0,Gdx.graphics.getDeltaTime()));
        if(Gdx.input.isKeyPressed(Input.Keys.LEFT))heading-=dt*1.8;
        if(Gdx.input.isKeyPressed(Input.Keys.RIGHT))heading+=dt*1.8;
        if(Gdx.input.isKeyPressed(Input.Keys.PAGE_UP))cameraPitch=Math.min(1.52,cameraPitch+dt*1.3);
        if(Gdx.input.isKeyPressed(Input.Keys.PAGE_DOWN))cameraPitch=Math.max(-1.52,cameraPitch-dt*1.3);
        double forward=0,strafe=0;
        if(Gdx.input.isKeyPressed(Input.Keys.W)||Gdx.input.isKeyPressed(Input.Keys.UP))forward+=1;
        if(Gdx.input.isKeyPressed(Input.Keys.S)||Gdx.input.isKeyPressed(Input.Keys.DOWN))forward-=1;
        if(Gdx.input.isKeyPressed(Input.Keys.D))strafe+=1;
        if(Gdx.input.isKeyPressed(Input.Keys.A))strafe-=1;
        double length=Math.hypot(forward,strafe);
        if(length>0){
            forward/=length;strafe/=length;
            double velocity=(Gdx.input.isKeyPressed(Input.Keys.SHIFT_LEFT)?6.8:3.5)*dt;
            double vx=(forward*Math.cos(heading)-strafe*Math.sin(heading))*velocity;
            double vy=(forward*Math.sin(heading)+strafe*Math.cos(heading))*velocity;
            if(world.canWalk(x+vx,y))x+=vx;
            if(world.canWalk(x,y+vy))y+=vy;
        }
        if(Gdx.input.isKeyJustPressed(Input.Keys.MINUS))actions.changeView(-4);
        if(Gdx.input.isKeyJustPressed(Input.Keys.EQUALS))actions.changeView(4);
        if(Gdx.input.isKeyJustPressed(Input.Keys.LEFT_BRACKET))
            worldTimeMs=Math.floorMod(worldTimeMs-WorldDayNight.DAY_MS/24,WorldDayNight.DAY_MS);
        if(Gdx.input.isKeyJustPressed(Input.Keys.RIGHT_BRACKET))
            worldTimeMs=(worldTimeMs+WorldDayNight.DAY_MS/24)%WorldDayNight.DAY_MS;
        worldTimeMs=(worldTimeMs+(long)(Gdx.graphics.getDeltaTime()*1000*timeSpeed))%WorldDayNight.DAY_MS;
    }

    private void renderMaterial(GpuModel model,float[] transforms,int offset,int count){
        model.mesh.setInstanceData(transforms,offset,count);
        shader.setUniformi("u_textured",model.texture==null?0:1);
        shader.setUniformi("u_diffuse",0);
        shader.setUniformi("u_alphaMode",model.material.mode().ordinal());
        shader.setUniformf("u_alphaCutoff",model.material.cutoff());
        shader.setUniformi("u_lens",model.material.lens());
        if(model.texture!=null)model.texture.bind(0);
        model.mesh.render(shader,GL20.GL_TRIANGLES,0,model.vertexCount);
    }

    private BlendedDraw transparentDraw(GpuModel model,FloatList transforms,int i){
        float[] pose=transforms.values;
        double cs=Math.cos(pose[i+2]), sn=Math.sin(pose[i+2]), scale=pose[i+3];
        double wx=pose[i]+scale*(model.centerX*cs-model.centerZ*sn);
        double wy=pose[i+5]+scale*model.centerY;
        double wz=pose[i+1]+scale*(model.centerX*sn+model.centerZ*cs);
        double depth=(wx-camera.position.x)*camera.direction.x+
            (wy-camera.position.y)*camera.direction.y+(wz-camera.position.z)*camera.direction.z;
        return new BlendedDraw(model,transforms,i,depth);
    }

    private void drawBlendedWindows(List<BlendedDraw> draws){
        if(draws.isEmpty())return;
        draws.sort(Comparator.comparingDouble(BlendedDraw::depth).reversed());
        Gdx.gl.glEnable(GL20.GL_DEPTH_TEST);
        Gdx.gl.glEnable(GL20.GL_BLEND);
        Gdx.gl.glBlendFunc(GL20.GL_SRC_ALPHA,GL20.GL_ONE_MINUS_SRC_ALPHA);
        Gdx.gl.glDepthMask(false);
        try{
            shader.bind();
            for(BlendedDraw draw:draws){
                renderMaterial(draw.model(),draw.transforms().values,draw.at(),7);
                drawCalls++;
            }
        }finally{
            Gdx.gl.glDepthMask(true);
            Gdx.gl.glDisable(GL20.GL_BLEND);
        }
    }

    private void drawWorld() {
        Gdx.gl.glEnable(GL20.GL_DEPTH_TEST);
        Gdx.gl.glDisable(GL20.GL_BLEND);
        Gdx.gl.glDepthMask(true);
        Gdx.gl.glDisable(GL20.GL_CULL_FACE);
        MaleficVeil.GpuFrame liveFrame=gameplay==null?null:gameplay.gpuFrame();
        if(liveFrame!=null){
            x=liveFrame.x();y=liveFrame.z();heading=liveFrame.yaw();cameraPitch=liveFrame.pitch();
            cameraHeight=1.65+liveFrame.footElevation();
            TruckView.Eye driver=liveFrame.driverEye();
            if(driver!=null){
                x=driver.x();y=driver.z();heading=driver.yaw();cameraPitch=driver.pitch();
                cameraHeight=driver.height();
            }
            worldTimeMs=(long)(WorldDayNight.DAY_MS*liveFrame.hour()/24.0);
        }
        camera.near=liveFrame!=null&&liveFrame.driverEye()!=null?.035f:.08f;
        if(playSmoke&&weatherMaterialProof){
            // Look outward from an existing roof-sheltered road toward a real
            // exposed road. All city buildings, roofs and occluders remain.
            x=weatherCamera.x();y=weatherCamera.z();
            cameraHeight=weatherCamera.height();
            heading=weatherCamera.heading();
            cameraPitch=-.27;
            visualDistance=85;
            worldTimeMs=WorldDayNight.DAY_MS/2;
        }
        if(lanWaterSmoke){
            var host=gameplay.gpuAuthoredWater();
            if(host==null||host.placements().size()!=1||
               !host.level().equals("seed-"+seed))
                throw new IllegalStateException("LAN GPU proof lost selected host water");
            hostWaterLevel=host.placements().get(0).y();
            x=66;y=66;cameraHeight=hostWaterLevel+68;
            heading=.24;cameraPitch=-1.52;visualDistance=240;
            worldTimeMs=WorldDayNight.DAY_MS/2;
        }
        environment=WorldDayNight.atElapsedMs(worldTimeMs);
        Gdx.gl.glClearColor(environment.hazeRed(),environment.hazeGreen(),environment.hazeBlue(),1);
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT|GL20.GL_DEPTH_BUFFER_BIT);
        camera.position.set((float)x,(float)cameraHeight,(float)y);
        double plane=Math.cos(cameraPitch);
        camera.direction.set((float)(Math.cos(heading)*plane),
            (float)Math.sin(cameraPitch),(float)(Math.sin(heading)*plane)).nor();
        camera.up.set(Vector3.Y);
        // At elevated inspection cameras the ground is farther away in 3D
        // than the horizontal view radius. The old far plane clipped entire
        // rooftops and produced near-empty fake-looking aerial screenshots.
        camera.far=(float)Math.max(visualDistance+12,
            Math.hypot(cameraHeight,visualDistance)+28);
        camera.update();
        skybox.render(environment,camera);
        Gdx.gl.glEnable(GL20.GL_DEPTH_TEST);
        int visibleTerrain=terrain.render(camera,environment,visualDistance+10);
        visibleTerrainPatches=visibleTerrain;
        visibleTerrainTriangles=terrain.visibleTriangles();

        visible.clear();
        visibleInstances=0;drawCalls=0;
        for(UrbanScene.ModelInstance placement:scene.nearby(x,y,visualDistance)){
            double dx=placement.x()-x,dy=placement.y()-y;
            double distance2=dx*dx+dy*dy;
            // Horizontal front/back rejection only applies to nearly level
            // ground cameras. It discarded HALF of the city when a pitched
            // overhead camera looked down at the streets behind its XY heading.
            boolean levelView=Math.abs(cameraPitch)<.55 && cameraHeight<20;
            if(levelView&&distance2>9 &&
                dx*Math.cos(heading)+dy*Math.sin(heading)<-2)continue;
            if(visibleInstances>=MAX_VISIBLE_MODELS)break;
            if(!models.containsKey(placement.model()))continue;
            visible.computeIfAbsent(placement.model(),ignore->new FloatList())
                .append(placement,roofExposure.exposure(placement,scene.models().get(placement.model())));
            visibleInstances++;
        }
        if(editorProject!=null)
            for(MaleficEditorProject.Placement item:editorProject.placements()){
                double dx=item.x()-x,dz=item.z()-y;
                if(dx*dx+dz*dz>visualDistance*visualDistance)continue;
                ensureAuthoringModel(item.model());
                var instance=item.instance();
                visible.computeIfAbsent(item.model(),unused->new FloatList())
                    .append(instance,roofExposure.exposure(instance,scene.models().get(item.model())));
                visibleInstances++;
            }
        // Preserve the fully depth-occluded Kenney city for the weather test,
        // but leave out walking host actors: they move between host weather
        // snapshots and are not static source-material evidence.
        if(liveFrame!=null&&!weatherMaterialProof){
            Map<String,GlbMesh> dynamic=gameplay.gpuDynamicMeshes();
            for(UrbanScene.ModelInstance entity:liveFrame.dynamic()){
                if(Math.hypot(entity.x()-x,entity.y()-y)>visualDistance)continue;
                if(!models.containsKey(entity.model()))
                    throw new IllegalStateException("Missing live GPU actor model "+entity.model());
                GlbMesh mesh=dynamic.get(entity.model());
                if(mesh==null)mesh=scene.models().get(entity.model());
                visible.computeIfAbsent(entity.model(),unused->new FloatList())
                    .append(entity,roofExposure.exposure(entity,mesh));
            }
        }
        shader.bind();
        shader.setUniformMatrix("u_projView",camera.combined);
        shader.setUniformf("u_eye",camera.position);
        shader.setUniformf("u_fogFar",visualDistance);
        shader.setUniformf("u_ambient",(float)environment.ambient());
        shader.setUniformf("u_lampStrength",(float)environment.lampStrength());
        shader.setUniformf("u_dayTint",environment.sunRed(),environment.sunGreen(),environment.sunBlue());
        shader.setUniformf("u_haze",environment.hazeRed(),environment.hazeGreen(),environment.hazeBlue());
        MaleficVeil.GpuFrame hostWeather=gameplay==null?null:gameplay.gpuFrame();
        shader.setUniformf("u_weatherRain",hostWeather==null?0f:(float)hostWeather.rain());
        shader.setUniformf("u_weatherSnow",hostWeather==null?0f:(float)hostWeather.snow());
        shader.setUniformi("u_roofVisibilityAudit",0);
        var nearest=lighting.nearby(x,cameraHeight,y,maxLights);
        activeLights=nearest.size();
        for(int i=0;i<nearest.size();i++){
            UrbanLighting.Light light=nearest.get(i);
            lightUniforms[4*i]=(float)light.x();
            lightUniforms[4*i+1]=(float)light.y();
            lightUniforms[4*i+2]=(float)light.z();
            lightUniforms[4*i+3]=(float)light.radius();
            lightPower[2*i]=(float)light.intensity();
            lightPower[2*i+1]=-1;
            var room=light.room();
            if(room!=null){
                lightPower[2*i+1]=(float)room.elevation();
                lightBounds[4*i]=(float)(room.minX()-.035);
                lightBounds[4*i+1]=(float)(room.minY()-.035);
                lightBounds[4*i+2]=(float)(room.maxX()+.035);
                lightBounds[4*i+3]=(float)(room.maxY()+.035);
            }
        }
        shader.setUniformi("u_lightCount",activeLights);
        shader.setUniform4fv("u_pointLights[0]",lightUniforms,0,lightUniforms.length);
        shader.setUniform4fv("u_lightBounds[0]",lightBounds,0,lightBounds.length);
        shader.setUniform2fv("u_lightPower[0]",lightPower,0,lightPower.length);
        List<BlendedDraw> transparent=new ArrayList<>();
        for(var entry:visible.entrySet()){
            List<GpuModel> geometry=models.get(entry.getKey());
            FloatList transforms=entry.getValue();
            if(geometry==null||transforms.size==0)continue;
            for(GpuModel gpu:geometry){
                if(transforms.size/7>gpu.capacity)
                    throw new IllegalStateException("Instance upload exceeds capacity "+entry.getKey());
                if(gpu.material.mode()==GlbMesh.AlphaMode.BLEND){
                    for(int at=0;at<transforms.size;at+=7)
                        transparent.add(transparentDraw(gpu,transforms,at));
                }else{
                    renderMaterial(gpu,transforms.values,0,transforms.size);
                    drawCalls++;
                }
            }
        }
        String weatherPreset=gameplay!=null&&gameplay.gpuFrame()!=null?
            gameplay.gpuFrame().weatherPreset():"CLEAR";
        if (editorSmoke) {
            // Repeat viewport captures at the same simulation phase across machines.
            // The paired refraction captures also share a phase within one run.
            oceanSeconds = frames >= 96 && frames <= 107 ? 0 : frames / 60.0;
        } else if (lanWaterSmoke) {
            oceanSeconds = 0;
        } else {
            oceanSeconds += Math.max(0, Math.min(.05, Gdx.graphics.getDeltaTime()));
        }
        // Paired diagnostic uses the SAME city, camera and seeded world;
        // stage one measures the scene without ocean draws, stage two with.
        // Neither mode changes host physics or climate.
        boolean baselineOceanOff=gallery&&
            Boolean.getBoolean("veil.gpu.oceanBenchmark")&&frames<180;
        if(gameplay!=null&&gameplay.gpuUsesHostWater()){
            // No untrusted local editor fallback while LAN join is in flight.
            // Diagnostic baseline clears only authored overlay, not sea parcels.
            var fromHost=gameplay.gpuAuthoredWater();
            if(lanWaterSmoke&&frames<24)
                ocean.syncAuthored(new dev.mrcalzon.water.WaterDocument("seed-"+seed,List.of()));
            else if(fromHost!=null){
                if(!fromHost.level().equals("seed-"+seed))
                    throw new IllegalStateException("Wrong-world host water reached renderer");
                ocean.syncAuthored(fromHost);
            }
        }else if(editorProject!=null)ocean.syncAuthored(editorSmoke&&editorRoofWaterOff?
            new dev.mrcalzon.water.WaterDocument("seed-"+seed,List.of()):
            editorProject.waterDocument());
        if(!baselineOceanOff)
            ocean.render(camera,environment,oceanSeconds,weatherPreset,visualDistance+10,
                renderWidth,HEIGHT,!editorRoofRefractionOff);
        // Vehicle glass composites over the completed outdoor view, including
        // the water pass, and still tests against the opaque scene and cab.
        if(!cabProofWithoutGlass)drawBlendedWindows(transparent);
        // These counters are measured in the actual OpenGL viewport; CPU
        // submission time is explicitly NOT presented as GPU execution time.
        if((smoke||gallery||playSmoke||editorSmoke)&&frames%15==0){
            var sea=ocean.stats();
            if(sea.vertexUploadBytes()!=0)
                throw new IllegalStateException("Ocean re-uploaded animated vertices every frame");
            System.out.println("OCEAN_GPU_PERF frame="+frames+
                " chunks="+sea.visibleChunks()+" triangles="+sea.drawnTriangles()+
                " calls="+sea.drawCalls()+" staticBytes="+sea.allocatedStaticBytes()+
                " uploadedFrameBytes="+sea.vertexUploadBytes()+
                " cpuSubmitMs="+String.format(java.util.Locale.ROOT,"%.3f",
                    sea.cpuSubmitNanos()/1_000_000.0)+
                " fps="+Gdx.graphics.getFramesPerSecond());
        }
        // Likewise, the first-person weapon animation is not a roofed city
        // material; keep it on the real gameplay path, not paired proof frames.
        if(liveFrame!=null&&!weatherMaterialProof)renderLiveWeapon(liveFrame);
        // Real 3D source-material acceptance cannot compare HUD notifications:
        // host messages expire between CLEAR and RAIN while scene geometry does
        // not. Hide ONLY the 2D HUD in this opt-in material proof; the actual
        // city, roofs, terrain, ocean, lights and instanced depth remain drawn.
        if(!weatherMaterialProof){
        Gdx.gl.glDisable(GL20.GL_DEPTH_TEST);
        sprites.setProjectionMatrix(new Matrix4().setToOrtho2D(0,0,renderWidth,HEIGHT));
        sprites.begin();
        if(gameplay!=null&&gameplay.gpuFrame()!=null&&!weatherMaterialProof)
            renderGpuWeather(sprites,gameplay.gpuFrame());
        if(menuBackdrop){
            // Foreground launcher paints its own source widgets; this viewport
            // is purely the live seeded world, never a fake static wallpaper.
        }else if(menu.running()&&editorMode){
            menu.panel(sprites,5,351,480,43);
            font.draw(sprites,"LEVEL EDITOR KIT / CITY A  F11 DOCK  CTRL+CLICK PICK",14,381);
            font.draw(sprites,"SEED "+seed+"  LAYER "+
                editorProject.placements().size()+"  WATER "+
                editorProject.waterDocument().placements().size()+"  MESHES "+visibleInstances,14,364);
            menu.band(sprites,4,5,renderWidth-8,23);
            font.draw(sprites,"WASD FLY  MOUSE LOOK  SPACE UP  CTRL DOWN  F11 PALETTE",12,20);
        }else if(menu.running()&&gameplay!=null){
            // While configuring/crafting, avoid drawing a second HUD, map,
            // toast and controls underneath the real in-game menu.
            if(gameplayMenu!=null&&!gameplayMenu.active())
                gameplayMenu.draw(sprites);
            else{
                MaleficVeil.GpuFrame live=gameplay.gpuFrame();
                if(live!=null)drawLiveHud(live);
            }
        }else if(menu.running()){
            font.draw(sprites,"THE MALEFIC VEIL  "+WorldDayNight.clock(environment.hour()),9,391);
            font.draw(sprites,"TILES "+visibleInstances+"  LAND "+visibleTerrain+"  DRAWS "+drawCalls+
                "  LAMPS "+activeLights+"  VIEW "+(int)visualDistance,9,367);
            font.draw(sprites,"WASD MOVE  MOUSE LOOK  [ ] TIME  F8 PERF  F10 GRAPHICS  ESC MENU",9,20);
        }else{
            menu.draw(sprites,font,visualDistance,maxLights,timeSpeed);
        }
        if(showGpuPerf){
            var sea=ocean.stats();
            menu.band(sprites,3,HEIGHT-59,342,54);
            font.draw(sprites,"F8 PERFORMANCE  FPS "+Gdx.graphics.getFramesPerSecond()+
                "  CITY DRAW "+drawCalls,10,HEIGHT-13);
            font.draw(sprites,"LAND "+visibleTerrainPatches+" PATCHES / "+
                visibleTerrainTriangles+" TRIANGLES  OBJECTS "+visibleInstances,
                10,HEIGHT-27);
            font.draw(sprites,"WATER "+sea.visibleChunks()+" BATCHES / "+
                sea.drawnTriangles()+" TRIANGLES  STATIC "+sea.allocatedStaticBytes()/1024+" KiB",
                10,HEIGHT-40);
            font.draw(sprites,"WATER CPU SUBMIT "+
                String.format(java.util.Locale.ROOT,"%.2f",sea.cpuSubmitNanos()/1_000_000.0)+
                "ms  GPU TIME NOT MEASURED",10,HEIGHT-53);
        }
        sprites.end();
        }
    }

    /** CI camera searches genuine seeded in-world props; never inserts showcase-only assets. */
    private void viewPlacedModel(String modelPrefix) {
        for(World.UrbanProp target:world.urbanProps){
            if(!target.model().startsWith(modelPrefix))continue;
            for(int step=3;step<=6;step++){
                for(int sector=0;sector<8;sector++){
                    double angle=sector*Math.PI/4;
                    double cx=target.x()+Math.cos(angle)*step;
                    double cy=target.y()+Math.sin(angle)*step;
                    if(!world.canWalk(cx,cy)||
                       !world.lineClear(cx,cy,target.x(),target.y()))continue;
                    x=cx;y=cy;
                    heading=Math.atan2(target.y()-cy,target.x()-cx);
                    visualDistance=48;
                    System.out.println("GPU_SCENE_PROOF model="+target.model()+
                        " world="+target.x()+","+target.y());
                    return;
                }
            }
        }
        throw new IllegalStateException("No visually reachable seeded "+modelPrefix+
            " in scene; cannot prove model integration");
    }

    /**
     * Pick a real under-roof street and a nearby exposed street for full-scene
     * material acceptance. A high aerial camera cannot see roofed surfaces:
     * passing the isolated-mesh probe alone is not enough.
     */
    private record WeatherCamera(double x,double z,double height,double heading){}

    private void chooseWeatherSceneRoads(){
        var roads=scene.instances().stream()
            .filter(p->p.model().startsWith("road-"))
            .filter(p->world.canWalk(p.x(),p.y())).toList();
        var sheltered=roads.stream()
            .filter(p->roofExposure.exposure(p,scene.models().get(p.model()))<.5f)
            .sorted(Comparator.comparingDouble(p->Math.hypot(p.x()-66,p.y()-66))).toList();
        var exposed=roads.stream()
            .filter(p->roofExposure.exposure(p,scene.models().get(p.model()))>=.5f).toList();
        for(var inside:sheltered)for(var outside:exposed){
            double dx=outside.x()-inside.x(),dz=outside.y()-inside.y();
            double distance=Math.hypot(dx,dz);
            if(distance<3||distance>13)continue;
            // Place the near floor ahead of the camera. A camera on the
            // covered tile itself may see only the exposed road beyond it.
            double x=inside.x()-2*dx/distance,z=inside.y()-2*dz/distance;
            double eye=inside.heightOffset()+1.35;
            if(!world.canWalk(x,z)||!roofExposure.covered(x,eye,z)||
               !world.lineClear(x,z,outside.x(),outside.y()))continue;
            weatherCamera=new WeatherCamera(x,z,eye,Math.atan2(dz,dx));
            System.out.println("GPU_WEATHER_SCENE_ROADS eye="+x+","+z+
                " sheltered="+inside.x()+","+inside.y()+
                " exposed="+outside.x()+","+outside.y());
            return;
        }
        throw new IllegalStateException("No walkable scene camera sees both covered and open roads");
    }

    /**
     * Render the ACTUAL static city instance batches with their roof meshes
     * and depth occluders retained. Green=visible sheltered material, red=
     * visible exposed material, black/other=terrain, empty or non-city pixels.
     * This test-only diagnostic is separate from the normal gameplay image.
     */
    private int[] weatherSceneVisibilityMask(){
        Gdx.gl.glDisable(GL20.GL_BLEND);
        Gdx.gl.glEnable(GL20.GL_DEPTH_TEST);
        Gdx.gl.glDepthMask(true);
        Gdx.gl.glClearColor(0,0,0,1);
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT|GL20.GL_DEPTH_BUFFER_BIT);
        terrain.render(camera,environment,visualDistance+10);
        shader.bind();
        shader.setUniformi("u_roofVisibilityAudit",1);
        for(var entry:visible.entrySet()){
            if(!scene.models().containsKey(entry.getKey()))continue;
            var geometry=models.get(entry.getKey());
            if(geometry==null)continue;
            FloatList instances=entry.getValue();
            for(var gpu:geometry){
                if(gpu.material.mode()!=GlbMesh.AlphaMode.BLEND)
                    renderMaterial(gpu,instances.values,0,instances.size);
            }
        }
        shader.setUniformi("u_roofVisibilityAudit",0);
        int[] mask=readWeatherProbePixels();
        int sheltered=0,exposed=0;
        for(int pixel:mask){
            if((pixel&0xffffff00)==0x00ff0000)sheltered++;
            else if((pixel&0xffffff00)==0xff000000)exposed++;
        }
        saveOceanBenchmarkFrame("gpu-weather-material-scene-visibility.png");
        if(sheltered<80||exposed<80)
            throw new IllegalStateException("Real depth-tested urban scene lacks both "
                +"visible material classes: sheltered="+sheltered+" exposed="+exposed);
        System.out.println("PASS GPU_WEATHER_SCENE_VISIBILITY sheltered="+sheltered+
            " exposed="+exposed+" realRoofs="+roofExposure.roofCount());
        return mask;
    }
    private static void verifyWeatherScenePixels(int[] clear,int[] current,int[] mask,
            String weather){
        if(clear==null||current==null||mask==null||clear.length!=current.length||
            mask.length!=clear.length)
            throw new IllegalStateException("Unpaired actual scene material frames");
        int coveredChanged=0,openChanged=0,coveredPixels=0,openPixels=0;
        for(int i=0;i<mask.length;i++){
            int tag=mask[i]&0xffffff00;
            if(tag==0x00ff0000){
                coveredPixels++;
                if(presentationRgbDistance(clear[i],current[i])>8)coveredChanged++;
            }else if(tag==0xff000000){
                openPixels++;
                if(presentationRgbDistance(clear[i],current[i])>24)openChanged++;
            }
        }
        if(coveredPixels<80||openPixels<80||coveredChanged>12||openChanged<80)
            throw new IllegalStateException("Real-scene roof/weather acceptance failed "
                +weather+": sheltered="+coveredChanged+"/"+coveredPixels+
                " exposed="+openChanged+"/"+openPixels);
        System.out.println("PASS GPU_WEATHER_SCENE_MATERIAL hostPreset="+weather+
            " shelteredChangedPixels="+coveredChanged+" exposedChangedPixels="+openChanged+
            " shelteredVisible="+coveredPixels+" exposedVisible="+openPixels);
    }

    /**
     * Weather CI renders the actual seeded Kenney GLB meshes and their real
     * instance transforms, isolated by the upward roof-ray exposure bit.
     * Omit occluders only in this material diagnostic: the full-scene clear,
     * rain and snow screenshots are captured separately. Identical camera,
     * daylight, source colors, depth and host-snapshot uniforms are retained.
     * This checks material shading, not whether a hidden roof-covered floor
     * is visible from above in the finished scene.
     */
    private int[] weatherMaterialProbe(boolean sheltered,String fileName){
        var frame=gameplay.gpuFrame();
        if(frame==null)throw new IllegalStateException("Missing host weather probe frame");
        Gdx.gl.glDisable(GL20.GL_BLEND);
        Gdx.gl.glEnable(GL20.GL_DEPTH_TEST);
        Gdx.gl.glDepthMask(true);
        Gdx.gl.glClearColor(0,0,0,1);
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT|GL20.GL_DEPTH_BUFFER_BIT);
        shader.bind();
        // The held-weapon pass deliberately clears weather uniforms; restore
        // the actual host values before drawing the material-only probe.
        shader.setUniformf("u_weatherRain",(float)frame.rain());
        shader.setUniformf("u_weatherSnow",(float)frame.snow());
        shader.setUniformf("u_fogFar",visualDistance);
        shader.setUniformi("u_diffuse",0);
        int actualStaticInstances=0;
        for(var entry:visible.entrySet()){
            if(!scene.models().containsKey(entry.getKey()))continue;
            FloatList originals=entry.getValue();
            float[] matched=new float[originals.size];
            int count=0;
            for(int i=0;i<originals.size;i+=7){
                if((originals.values[i+6]<.5f)!=sheltered)continue;
                System.arraycopy(originals.values,i,matched,count,7);
                count+=7;
            }
            if(count==0)continue;
            actualStaticInstances+=count/7;
            for(GpuModel gpu:models.get(entry.getKey())){
                if(gpu.material.mode()!=GlbMesh.AlphaMode.BLEND)
                    renderMaterial(gpu,matched,0,count);
            }
        }
        int[] pixels=readWeatherProbePixels();
        int colored=0;
        for(int pixel:pixels)if((pixel&0xffffff00)!=0)colored++;
        if(actualStaticInstances==0||colored<60)
            throw new IllegalStateException("No real "+(sheltered?"sheltered":"exposed")+
                " city material in GPU probe: instances="+actualStaticInstances+
                " pixels="+colored);
        saveOceanBenchmarkFrame(fileName);
        System.out.println("GPU_WEATHER_SOURCE_PROBE class="+
            (sheltered?"sheltered":"exposed")+" preset="+frame.weatherPreset()+
            " realInstances="+actualStaticInstances+" materialPixels="+colored);
        return pixels;
    }
    private int[] readWeatherProbePixels(){
        Pixmap readback=Pixmap.createFromFrameBuffer(0,0,renderWidth,HEIGHT);
        try{
            int[] pixels=new int[renderWidth*HEIGHT];
            for(int py=0;py<HEIGHT;py++)
                for(int px=0;px<renderWidth;px++)
                    pixels[py*renderWidth+px]=readback.getPixel(px,py);
            return pixels;
        }finally{readback.dispose();}
    }
    private static int assertWeatherMaterialPixels(int[] clear,int[] weather,
            boolean sheltered,String preset){
        if(clear==null||weather==null||clear.length!=weather.length)
            throw new IllegalStateException("Missing paired source material probe "+preset);
        int materialPixels=0,changed=0;
        for(int i=0;i<clear.length;i++){
            if((clear[i]&0xffffff00)!=0)materialPixels++;
            if(presentationRgbDistance(clear[i],weather[i])!=0)changed++;
        }
        if(materialPixels<60)
            throw new IllegalStateException("Material proof has no real source pixels "+preset);
        if(sheltered&&changed!=0)
            throw new IllegalStateException("Roof-sheltered 3D material changed in "+preset+
                ": "+changed+" RGB pixels");
        if(!sheltered&&changed<80)
            throw new IllegalStateException("Exposed 3D material did not visibly react to "+
                preset+": "+changed+" RGB pixels");
        return changed;
    }

    private void prepareTruckProof(int id,boolean loaded,double glance){
        try{
            javax.swing.SwingUtilities.invokeAndWait(()->gameplay.gpuSmokeTruck(id,loaded,glance));
        }catch(Exception ex){throw new IllegalStateException("Cannot stage authoritative cab proof",ex);}
    }

    private void checkTruckProof(String exterior,boolean loaded){
        var frame=gameplay.gpuFrame();
        if(frame==null||frame.driverEye()==null||camera.near!=.035f||
            !frame.dynamic().stream().anyMatch(i->i.model().equals(VehicleCabin.modelId(exterior))
                &&Math.hypot(i.x()-x,i.y()-y)<1.1)||
            frame.dynamic().stream().anyMatch(i->i.model().equals(exterior+"-cargo")
                &&Math.hypot(i.x()-x,i.y()-y)<1.5)!=loaded)
            throw new IllegalStateException("Wrong seated or loaded cabin for "+exterior);
        var body=models.get(exterior);
        if(body==null||body.stream().filter(m->m.material.mode()==GlbMesh.AlphaMode.BLEND).count()<3)
            throw new IllegalStateException("Missing independent glazed planes for "+exterior);
    }

    private void saveFrame(String filename) {
        // Read back the *actual* GPU framebuffer, correcting GL's bottom-left origin.
        Pixmap pixels=Pixmap.createFromFrameBuffer(0,0,renderWidth,HEIGHT);
        Pixmap flipped=new Pixmap(renderWidth,HEIGHT,Pixmap.Format.RGBA8888);
        for(int row=0;row<HEIGHT;row++)for(int col=0;col<renderWidth;col++)
            flipped.drawPixel(col,HEIGHT-1-row,pixels.getPixel(col,row));
        java.nio.file.Path captureRoot = editorSmoke
            ? editorSmokeEvidence : java.nio.file.Path.of("build/test-visuals");
        FileHandle destination = Gdx.files.absolute(captureRoot.resolve(filename).toAbsolutePath().toString());
        destination.parent().mkdirs();
        PixmapIO.writePNG(destination,flipped);
        Set<Integer> colors=new HashSet<>();
        for(int yy=24;yy<170;yy+=4)for(int xx=8;xx<renderWidth-8;xx+=4)
            colors.add(flipped.getPixel(xx,yy));
        pixels.dispose();flipped.dispose();
        // An exterior vista may legitimately contain only water/terrain, with no
        // city model in front of the camera. Reject blank terrain and missing
        // city meshes independently; never assert that the ocean has street props.
        boolean exterior=gallery && (focusCity!='A'||
            galleryViews[galleryIndex].name().contains("outside") ||
            galleryViews[galleryIndex].name().contains("embankment") ||
            galleryViews[galleryIndex].name().contains("foundation"));
        if(colors.size()<18||visibleTerrainPatches<1||
           (!exterior&&(visibleInstances<5||drawCalls<3)))
            throw new IllegalStateException("GPU frame lacks required scene geometry: colors="+
                colors.size()+" instances="+visibleInstances+" calls="+drawCalls+
                " patches="+visibleTerrainPatches+" exterior="+exterior);
        System.out.println("PASS GPU_KENNEY_SMOKE screenshot="+destination.path()+
            " visibleInstances="+visibleInstances+" instancedDrawCalls="+drawCalls+
            " variedColors="+colors.size());
    }

    /** Benchmark imagery has its OWN paired-pixel assertion below. Normal
     * smoke/gallery captures retain their distinct city-geometry color gate. */
    private void saveOceanBenchmarkFrame(String filename){
        Pixmap pixels=Pixmap.createFromFrameBuffer(0,0,renderWidth,HEIGHT);
        Pixmap flip=new Pixmap(renderWidth,HEIGHT,Pixmap.Format.RGBA8888);
        try{
            for(int py=0;py<HEIGHT;py++)
                for(int px=0;px<renderWidth;px++)
                    flip.drawPixel(px,HEIGHT-1-py,pixels.getPixel(px,py));
            FileHandle destination=Gdx.files.absolute(
                new java.io.File("build/test-visuals/"+filename).getAbsolutePath());
            destination.parent().mkdirs();
            PixmapIO.writePNG(destination,flip);
        }finally{
            flip.dispose();pixels.dispose();
        }
    }
    /** A sparse paired RGB readback proves that OpenGL actually drew water
     * into the visible world. Merely submitting triangles is insufficient. */
    private int[] oceanSamplePixels(){
        Pixmap pixels=Pixmap.createFromFrameBuffer(0,0,renderWidth,HEIGHT);
        try{
            int count=0;
            int[] sampled=new int[((HEIGHT-72+3)/4)*((renderWidth-16+3)/4)];
            for(int py=36;py<HEIGHT-36;py+=4)
                for(int px=8;px<renderWidth-8;px+=4)
                    sampled[count++]=pixels.getPixel(px,py);
            return java.util.Arrays.copyOf(sampled,count);
        }finally{pixels.dispose();}
    }
    /** Read the genuine opaque terrain/structure depth from the GL framebuffer. */
    private java.nio.FloatBuffer editorOpaqueDepth(){
        java.nio.ByteBuffer bytes=java.nio.ByteBuffer
            .allocateDirect(renderWidth*HEIGHT*Float.BYTES)
            .order(java.nio.ByteOrder.nativeOrder());
        Gdx.gl.glReadPixels(0,0,renderWidth,HEIGHT,
            GL20.GL_DEPTH_COMPONENT,GL20.GL_FLOAT,bytes);
        return bytes.asFloatBuffer();
    }
    /** Project actual framebuffer samples onto the sea-level source map.
     * Classification uses source wet parcels, NEVER the rendered water color.
     * The +/-2m margin keeps wave parallax and parcel edges out of controls:
     * 1 = wholly wet, -1 = wholly dry, 0 = mixed/unusable sample.
     * Only the deterministic near-vertical coastal benchmark invokes this.
     */
    private byte[] oceanSourceMask(){
        if(coastalSource==null)throw new IllegalStateException("Missing SDK source mask");
        byte[] mask=new byte[((HEIGHT-72+3)/4)*((renderWidth-16+3)/4)];
        int n=0;
        for(int py=36;py<HEIGHT-36;py+=4)
            for(int px=8;px<renderWidth-8;px+=4){
                // Compute the ray in the OFFSCREEN framebuffer's own GL
                // coordinates. Camera.getPickRay() uses the physical window
                // height, which may differ from this 640x400 render target.
                var atNear=new Vector3(
                    2f*(px+.5f)/renderWidth-1f,
                    2f*(py+.5f)/HEIGHT-1f,-1f).prj(camera.invProjectionView);
                var direction=atNear.sub(camera.position).nor();
                if(direction.y>=-.001){n++;continue;}
                double t=(VeilOcean.SEA_LEVEL-camera.position.y)/direction.y;
                if(t<=0||t>camera.far){n++;continue;}
                double wx=camera.position.x+t*direction.x;
                double wz=camera.position.z+t*direction.z;
                boolean allWet=true,allDry=true;
                for(double ox:new double[]{-2,0,2})
                    for(double oz:new double[]{-2,0,2}){
                        boolean wet=coastalSource.wet(wx+ox,wz+oz);
                        allWet&=wet;allDry&=!wet;
                    }
                mask[n++]=(byte)(allWet?1:allDry?-1:0);
            }
        return mask;
    }
    @Override public void render() {
        // Purely visual diagnostics: F8 never enters host gameplay controls
        // and never affects world simulation, purchases, or permissions.
        if(Gdx.input!=null&&Gdx.input.isKeyJustPressed(Input.Keys.F8))
            showGpuPerf=!showGpuPerf;
        if(gameplay!=null&&gameplayMenu!=null&&gameplayMenu.active()&&
            Gdx.input.isKeyJustPressed(Input.Keys.F1))
            controlHelpVisible=!controlHelpVisible;
        // Real frame-start cadence, including prior GPU presentation and
        // swap/vsync delays. First 30 frames are warmup, not benchmark data.
        if(gallery&&Boolean.getBoolean("veil.gpu.oceanBenchmark")){
            long now=System.nanoTime();
            if(oceanBenchmarkPreviousNs!=0){
                double cadenceMs=(now-oceanBenchmarkPreviousNs)/1_000_000.0;
                if(frames>=30&&frames<180)
                    oceanBaselineFrameMs.add(cadenceMs);
                else if(frames>=210&&frames<360)
                    oceanBenchmarkFrameMs.add(cadenceMs);
            }
            oceanBenchmarkPreviousNs=now;
        }
        if(menuBackdrop){
            menuTime+=Math.min(.1f,Gdx.graphics.getDeltaTime());
            x=67+Math.sin(menuTime*.10)*9;
            y=67+Math.cos(menuTime*.08)*11;
            heading=.35+Math.sin(menuTime*.04)*.47;
            cameraPitch=-.45+Math.cos(menuTime*.055)*.10;
            cameraHeight=31+Math.cos(menuTime*.065)*4;
        }else if(editorMode&&!editorSmoke)editorControls();
        else if(gameplay!=null&&!playSmoke)liveControls();
        else if(gameplay==null&&!smoke&&!gallery&&!editorMode)control();
        // Handle backend-dependent resize delivery before rendering the frame.
        if(framebuffer==null||renderWidth!=GpuScreenLayout.width(
            Gdx.graphics.getWidth(),Gdx.graphics.getHeight()))
            resize(Gdx.graphics.getWidth(),Gdx.graphics.getHeight());
        framebuffer.begin();
        drawWorld();
        if(menuBackdrop&&launcherOverlay!=null)launcherOverlay.run();
        if(gallery){
            frames++;
            if(Boolean.getBoolean("veil.gpu.oceanBenchmark")){
                if(frames==179){
                    oceanBaselinePixels=oceanSamplePixels();
                    saveOceanBenchmarkFrame("gpu-ocean-coastal-no-water.png");
                }
                if(frames==360){
                    var waterStats=ocean.stats();
                    int[] nowPixels=oceanSamplePixels();
                    if(oceanBaselinePixels==null||
                       nowPixels.length!=oceanBaselinePixels.length)
                        throw new IllegalStateException("Missing paired GPU water readback");
                    int changed=0;
                    for(int i=0;i<nowPixels.length;i++){
                        int a=nowPixels[i],b=oceanBaselinePixels[i];
                        int delta=Math.abs(((a>>>24)&255)-((b>>>24)&255))+
                            Math.abs(((a>>>16)&255)-((b>>>16)&255))+
                            Math.abs(((a>>>8)&255)-((b>>>8)&255));
                        if(delta>36)changed++;
                    }
                    if(changed<200)
                        throw new IllegalStateException("Ocean was not visibly rendered: changed="+
                            changed+"/"+nowPixels.length+" sampled pixels");
                    // Independent positive (wet) and negative (dry) controls.
                    // Both frames used the same seed, city, camera and opaque
                    // terrain/depth test; only actual GPU ocean draws differ.
                    byte[] sourceMask=oceanSourceMask();
                    if(sourceMask.length!=nowPixels.length)
                        throw new IllegalStateException("Invalid source-pixel mask length");
                    int wetSamples=0,drySamples=0,wetChanged=0,dryChanged=0;
                    for(int i=0;i<sourceMask.length;i++){
                        int a=nowPixels[i],b=oceanBaselinePixels[i];
                        int delta=Math.abs(((a>>>24)&255)-((b>>>24)&255))+
                            Math.abs(((a>>>16)&255)-((b>>>16)&255))+
                            Math.abs(((a>>>8)&255)-((b>>>8)&255));
                        if(sourceMask[i]==1){wetSamples++;if(delta>36)wetChanged++;}
                        if(sourceMask[i]==-1){drySamples++;if(delta>36)dryChanged++;}
                    }
                    // The deliberately coastal camera must show both regions.
                    // Require visible shading ON source water and preserve the
                    // land control without pretending this proves roof occlusion
                    // or depth-buffer refraction (separate later validations).
                    if(wetSamples<40||drySamples<40||wetChanged<40||
                       dryChanged>Math.max(10,drySamples/50))
                        throw new IllegalStateException("Source-masked ocean GPU proof failed:"+
                            " wet="+wetChanged+"/"+wetSamples+
                            " dry="+dryChanged+"/"+drySamples);
                    System.out.println("PASS GPU_OCEAN_SOURCE_MASK seed="+seed+
                        " city="+focusCity+" wetChanged="+wetChanged+
                        " wetSamples="+wetSamples+" dryChanged="+dryChanged+
                        " drySamples="+drySamples+" (depth-tested same-pose frames)");
                    if(waterStats.visibleChunks()==0||waterStats.drawnTriangles()==0||
                       waterStats.vertexUploadBytes()!=0||
                       oceanBenchmarkFrameMs.size()<100||
                       oceanBaselineFrameMs.size()<100)
                        throw new IllegalStateException(
                            "Invalid paired coastal ocean benchmark: "+waterStats+
                            " samples="+oceanBenchmarkFrameMs.size()+
                            " baseline="+oceanBaselineFrameMs.size());
                    var withWater=new java.util.ArrayList<>(oceanBenchmarkFrameMs);
                    var withoutWater=new java.util.ArrayList<>(oceanBaselineFrameMs);
                    java.util.Collections.sort(withWater);
                    java.util.Collections.sort(withoutWater);
                    double seaAverage=withWater.stream().mapToDouble(Double::doubleValue)
                        .average().orElseThrow();
                    double baseAverage=withoutWater.stream().mapToDouble(Double::doubleValue)
                        .average().orElseThrow();
                    double seaP95=withWater.get((int)Math.ceil(withWater.size()*.95)-1);
                    double baseP95=withoutWater.get((int)Math.ceil(withoutWater.size()*.95)-1);
                    // Runner-speed-independent catastrophic regression gate:
                    // the same camera and world are measured in adjacent
                    // phases. Slack permits software Mesa/CI noise while
                    // catching runaway shaders or draw-call multipliers.
                    if(seaAverage>baseAverage*1.8+4.0||
                       seaP95>baseP95*2.0+6.0)
                        throw new IllegalStateException(String.format(
                            java.util.Locale.ROOT,
                            "GPU ocean frame-cost budget exceeded baselineAvg=%.3f oceanAvg=%.3f baselineP95=%.3f oceanP95=%.3f",
                            baseAverage,seaAverage,baseP95,seaP95));
                    System.out.printf(java.util.Locale.ROOT,
                        "PASS GPU_OCEAN_BENCHMARK samples=%d baselineAvgMs=%.3f oceanAvgMs=%.3f oceanDeltaMs=%.3f baselineP95Ms=%.3f oceanP95Ms=%.3f baselineFPS=%.2f oceanFPS=%.2f oceanChunks=%d triangles=%d calls=%d uploadedFrameBytes=%d staticBytes=%d changedPixels=%d%n",
                        withWater.size(),baseAverage,seaAverage,seaAverage-baseAverage,
                        baseP95,seaP95,1000.0/baseAverage,1000.0/seaAverage,
                        waterStats.visibleChunks(),waterStats.drawnTriangles(),
                        waterStats.drawCalls(),waterStats.vertexUploadBytes(),
                        waterStats.allocatedStaticBytes(),changed);
                    saveOceanBenchmarkFrame("gpu-ocean-coastal-benchmark.png");
                    framebuffer.end();Gdx.app.exit();return;
                }
            }else if(frames%5==0){
                GalleryView view=galleryViews[galleryIndex];
                if(focusCity=='A'&&view.name().equals("04-city-overhead")&&
                   visibleInstances<world.urbanProps.size())
                    throw new IllegalStateException("Overhead city rendered an incomplete radius: "+
                        visibleInstances+" of "+world.urbanProps.size()+" authored tiles");
                saveFrame("gallery-seed-"+seed+"-city-"+focusCity+"-"+view.name()+".png");
                String log="GALLERY_CAPTURE seed="+seed+" city="+focusCity+" view="+view.name()+
                    " camera="+x+","+cameraHeight+","+y+
                    " heading="+heading+" pitch="+cameraPitch+
                    " time="+WorldDayNight.clock(environment.hour())+
                    " tiles="+visibleInstances+" drawCalls="+drawCalls+
                    " terrainPatches="+visibleTerrainPatches+
                    " terrainTriangles="+visibleTerrainTriangles+
                    " groundElevation="+vista.sample(x,y).elevation();
                System.out.println(log);
                galleryIndex++;
                if(galleryIndex==galleryViews.length){
                    framebuffer.end();Gdx.app.exit();return;
                }
                setGalleryView(galleryViews[galleryIndex]);
            }
        }
        if(lanWaterSmoke){
            frames++;
            if(frames==16){
                if(ocean.authoredTriangles()!=0)
                    throw new IllegalStateException("Host-water dry baseline has authored triangles");
                hostWaterDryPixels=oceanSamplePixels();
                saveOceanBenchmarkFrame("gpu-host-selected-water-dry.png");
            }else if(frames==40){
                var document=gameplay.gpuAuthoredWater();
                if(document==null||document.placements().size()!=1||
                   !document.placements().get(0).id().equals("courtyard-pool")||
                   document.placements().get(0).shape()!=
                       dev.mrcalzon.water.WaterPlacement.Shape.OCTAGON||
                   !document.level().equals("seed-"+seed)||
                   ocean.authoredTriangles()!=8||ocean.lastAuthoredDraws()<1)
                    throw new IllegalStateException("Selected host octagon not drawn by GL");
                int[] now=oceanSamplePixels();
                if(hostWaterDryPixels==null||hostWaterDryPixels.length!=now.length)
                    throw new IllegalStateException("Missing paired host-water readback");
                int wet=0,dry=0,wetChanged=0,dryChanged=0,index=0;
                for(int py=36;py<HEIGHT-36;py+=4)
                    for(int px=8;px<renderWidth-8;px+=4){
                        int delta=presentationRgbDistance(now[index],hostWaterDryPixels[index]);
                        index++;
                        var near=new Vector3(2f*(px+.5f)/renderWidth-1f,
                            2f*(py+.5f)/HEIGHT-1f,-1f)
                            .prj(camera.invProjectionView);
                        var direction=near.sub(camera.position).nor();
                        if(direction.y>=-.001f)continue;
                        double t=(hostWaterLevel-camera.position.y)/direction.y;
                        if(t<=0||t>camera.far)continue;
                        double wx=camera.position.x+t*direction.x;
                        double wz=camera.position.z+t*direction.z;
                        // Conservative octagon interior/exterior; no edge pixels.
                        if(Math.abs(wx-66)<8&&Math.abs(wz-66)<8){
                            wet++;if(delta>36)wetChanged++;
                        }else if(Math.abs(wx-66)>25||Math.abs(wz-66)>25){
                            dry++;if(delta>36)dryChanged++;
                        }
                    }
                saveOceanBenchmarkFrame("gpu-host-selected-water-wet.png");
                System.out.println("HOST_SELECTED_WATER_PIXELS wet="+wetChanged+"/"+wet+
                    " dry="+dryChanged+"/"+dry+" triangles="+ocean.authoredTriangles()+
                    " draws="+ocean.lastAuthoredDraws());
                if(wet<35||wetChanged<35||dry<80||
                   dryChanged>Math.max(12,dry/50))
                    throw new IllegalStateException("LAN host water failed GL wet/dry controls");
                System.out.println("PASS HOST_SELECTED_WATER_GPU seed="+seed+
                    " clients=2 water=courtyard-pool shape=OCTAGON revision="+
                    document.revision()+" wetChanged="+wetChanged+
                    " dryChanged="+dryChanged+" triangles=8");
                framebuffer.end();Gdx.app.exit();return;
            }
        }
        if(editorSmoke){
            frames++;
            if(frames==10){
                var registered=editorProject.modelIds();
                if(!registered.containsAll(CityEditorParts.ids()))
                    throw new IllegalStateException("City A pilot parts missing from editor palette");
                for(String id:CityEditorParts.ids())ensureAuthoringModel(id);
                System.out.println("PASS EDITOR_CITY_PARTS_OPENGL registered="+CityEditorParts.ids().size());
                verifyEditorCityPilots();
                String model="detail-bench";
                ensureAuthoringModel(model);
                registered.stream().filter(id -> id.startsWith("ggbot-")).min(String::compareTo).ifPresent(this::ensureAuthoringModel);
                editorTestHistory.execute(()->{
                    smokeObject=editorProject.add(model,65.0,62.0,0,1.25,0).id();
                });
                editorTestHistory.execute(()->editorProject.transform(
                    smokeObject,65.5,62.0,.25,1.25,0));
                if(!editorTestHistory.undo()||
                   Math.abs(editorProject.get(smokeObject).x()-65.0)>.0001)
                    throw new IllegalStateException("Portable editor undo failed");
                if(!editorTestHistory.redo()||
                   Math.abs(editorProject.get(smokeObject).x()-65.5)>.0001)
                    throw new IllegalStateException("Portable editor redo failed");
                try{
                    editorProject.save();
                    new MaleficEditorProject(world).get(smokeObject);
                    var waterModel=editorProject.water();
                    double surface=Math.max(1.5,
                        vista.sample(65.5,62).elevation()+1.5);
                    smokeWater=waterModel.add(65.5,surface,62,6,6);
                    waterModel.edit("$shape","OCTAGON");
                    editorProject.saveWater();
                    var saved=new MaleficEditorProject(world).waterDocument();
                    if(saved.placements().size()!=1||
                       !saved.placements().get(0).id().equals(smokeWater)||
                       saved.placements().get(0).shape()!=
                           dev.mrcalzon.water.WaterPlacement.Shape.OCTAGON||
                       !saved.revision().equals(waterModel.document().revision()))
                        throw new IllegalStateException("Live water editor document did not roundtrip");
                }catch(java.io.IOException bad){
                    throw new IllegalStateException("Editor/water save-reload failed",bad);
                }
            }
            if(frames==20){
                if(ocean.authoredTriangles()!=8||ocean.lastAuthoredDraws()<1)
                    throw new IllegalStateException("Original octagon not visible before edit");
                smokeWaterBeforePixels=oceanSamplePixels();
                smokeWaterBeforeRevision=editorProject.waterDocument().revision();
                saveFrame("gpu-standalone-editor-water-before.png");
            }
            if(frames==32){
                var model=editorProject.water();
                var selected=model.selected();
                if(selected.size()!=1||!selected.get(0).id().equals(smokeWater))
                    throw new IllegalStateException("Original water selection was lost");
                var original=selected.get(0);
                boolean rejected=false;
                try{editorProject.moveSelectedWaterTo(Double.NaN,65);}
                catch(IllegalArgumentException expected){rejected=true;}
                if(!rejected||!model.document().revision().equals(smokeWaterBeforeRevision))
                    throw new IllegalStateException("Invalid water move corrupted document");
                model.select(List.of());
                rejected=false;
                try{editorProject.moveSelectedWaterTo(69,65);}
                catch(IllegalStateException expected){rejected=true;}
                if(!rejected||!model.document().revision().equals(smokeWaterBeforeRevision))
                    throw new IllegalStateException("Unselected water move was accepted");
                model.select(List.of(smokeWater));
                // This is the same camera-relocation operation exposed by the
                // native dock; the portable inspector already edits dimensions
                // and footprints without a second water implementation.
                editorProject.moveSelectedWaterTo(69,65);
                model.edit("$shape","SQUARE");
                model.edit("$width",9.5);
                String editedRevision=model.document().revision();
                if(editedRevision.equals(smokeWaterBeforeRevision))
                    throw new IllegalStateException("Existing water edit did not publish revision");
                rejected=false;
                try{model.edit("$width",.01);}
                catch(IllegalArgumentException expected){rejected=true;}
                if(!rejected||!model.document().revision().equals(editedRevision))
                    throw new IllegalStateException("Malformed water resize corrupted document");
                boolean staleSaveRejected=false;
                try{editorProject.saveWater(smokeWaterBeforeRevision);}
                catch(java.io.IOException expected){staleSaveRejected=true;}
                if(!staleSaveRejected||
                   !editorProject.waterDocument().revision().equals(editedRevision))
                    throw new IllegalStateException("Stale UI water revision was accepted");
                try{
                    editorProject.saveWater(editedRevision);
                    var saved=new MaleficEditorProject(world).waterDocument();
                    if(saved.placements().size()!=1||
                       !saved.revision().equals(editedRevision)||
                       !saved.placements().get(0).id().equals(smokeWater)||
                       saved.placements().get(0).shape()!=
                           dev.mrcalzon.water.WaterPlacement.Shape.SQUARE||
                       Math.abs(saved.placements().get(0).x()-69)>.0001||
                       Math.abs(saved.placements().get(0).z()-65)>.0001||
                       Math.abs(saved.placements().get(0).width()-9.5)>.0001||
                       Math.abs(saved.placements().get(0).y()-original.y())>.0001)
                        throw new IllegalStateException("Edited water placement failed save/reopen");
                    // Force the live GPU renderer to consume a *cleanly reloaded*
                    // document, not the in-memory object that happened to save.
                    editorProject.reloadWater();
                    if(!editedRevision.equals(editorProject.waterDocument().revision()))
                        throw new IllegalStateException("Reload did not publish edited water");
                    // The old inspector model must be detached: its later edits
                    // cannot replace the live document consumed by the GPU.
                    model.add(81,original.y(),78,3,3);
                    if(!editedRevision.equals(editorProject.waterDocument().revision()))
                        throw new IllegalStateException("Detached water model republished old state");
                    // Simulate two genuine editor instances saving the SAME
                    // world; the first may not silently destroy newer disk work.
                    var peer=new MaleficEditorProject(world);
                    peer.water().add(83,original.y(),78,3,3);
                    peer.saveWater();
                    String peerRevision=peer.waterDocument().revision();
                    boolean conflictRejected=false;
                    try{editorProject.saveWater(editedRevision);}
                    catch(java.io.IOException expected){conflictRejected=true;}
                    if(!conflictRejected||
                       !new MaleficEditorProject(world).waterDocument().revision()
                           .equals(peerRevision))
                        throw new IllegalStateException("Concurrent water save clobbered disk");
                    peer.undoWaterEdit();
                    peer.saveWater();
                    editorProject.saveWater(editedRevision);
                    if(!new MaleficEditorProject(world).waterDocument().revision()
                           .equals(editedRevision))
                        throw new IllegalStateException("Water save did not recover after conflict");
                    System.out.println("PASS LIVE_WATER_EDITOR_REVISION_GUARD"+
                        " staleUi=true detached=true diskConflict=true"+
                        " restoredRevision="+editedRevision);
                }catch(java.io.IOException bad){
                    throw new IllegalStateException("Edited water save/reopen failed",bad);
                }
            }
            if(frames==48){
                if(ocean.authoredTriangles()!=4||ocean.lastAuthoredDraws()<1)
                    throw new IllegalStateException(
                        "Edited square water mesh was not rebuilt/rendered after reload");
                int[] after=oceanSamplePixels();
                if(smokeWaterBeforePixels==null||
                   after.length!=smokeWaterBeforePixels.length)
                    throw new IllegalStateException("Missing paired water frame readback");
                int changed=0;
                for(int i=0;i<after.length;i++){
                    int a=smokeWaterBeforePixels[i],b=after[i];
                    int delta=Math.abs(((a>>>16)&255)-((b>>>16)&255))+
                        Math.abs(((a>>>8)&255)-((b>>>8)&255))+
                        Math.abs((a&255)-(b&255));
                    if(delta>40)changed++;
                }
                if(changed<40)
                    throw new IllegalStateException(
                        "Edited water produced insufficient real GPU pixel change: "+changed);
                smokeWaterEditedPixels=after;
                saveFrame("gpu-standalone-editor-water-after.png");
                System.out.println("PASS LIVE_WATER_EDITOR_GPU_EDIT water="+smokeWater+
                    " originalTriangles=8 editedTriangles="+ocean.authoredTriangles()+
                    " changedPixels="+changed+
                    " savedRevision="+editorProject.waterDocument().revision());
            }
            if(frames==50){
                // Move the existing reloaded water body; SDK owns history.
                var model=editorProject.water();
                model.select(List.of(smokeWater));
                var selected=model.selected();
                if(selected.size()!=1||!selected.get(0).id().equals(smokeWater))
                    throw new IllegalStateException("Reloaded water could not be reselected");
                smokeWaterUndoRevision=model.document().revision();
                editorProject.moveSelectedWaterTo(65.5,62);
                var moved=model.selected();
                if(moved.size()!=1||!moved.get(0).id().equals(smokeWater)||
                   Math.abs(moved.get(0).x()-65.5)>.0001||
                   Math.abs(moved.get(0).z()-62)>.0001||
                   Math.abs(moved.get(0).y()-selected.get(0).y())>.0001||
                   moved.get(0).shape()!=selected.get(0).shape()||
                   model.document().revision().equals(smokeWaterUndoRevision))
                    throw new IllegalStateException("Water move lost identity, shape, elevation or revision");
            }
            if(frames==59){
                if(ocean.authoredTriangles()!=4||ocean.lastAuthoredDraws()<1)
                    throw new IllegalStateException("Moved square water not visible in GL scene");
                smokeWaterMovedPixels=oceanSamplePixels();
                if(smokeWaterEditedPixels==null||
                   smokeWaterMovedPixels.length!=smokeWaterEditedPixels.length)
                    throw new IllegalStateException("Missing moved water GPU image");
                int changed=0;
                for(int i=0;i<smokeWaterMovedPixels.length;i++){
                    int a=smokeWaterEditedPixels[i],b=smokeWaterMovedPixels[i];
                    int delta=Math.abs(((a>>>16)&255)-((b>>>16)&255))+
                        Math.abs(((a>>>8)&255)-((b>>>8)&255))+
                        Math.abs((a&255)-(b&255));
                    if(delta>40)changed++;
                }
                if(changed<40)throw new IllegalStateException(
                    "Water move did not alter real GPU pixels: "+changed);
                saveFrame("gpu-standalone-editor-water-moved.png");
            }
            if(frames==62){
                var model=editorProject.water();
                editorProject.undoWaterEdit();
                var restored=model.selected();
                if(!model.document().revision().equals(smokeWaterUndoRevision)||
                   restored.size()!=1||!restored.get(0).id().equals(smokeWater)||
                   Math.abs(restored.get(0).x()-69)>.0001||
                   Math.abs(restored.get(0).z()-65)>.0001||
                   restored.get(0).shape()!=dev.mrcalzon.water.WaterPlacement.Shape.SQUARE)
                    throw new IllegalStateException("Undo lost original water selection or geometry");
                editorProject.redoWaterEdit();
                if(model.document().revision().equals(smokeWaterUndoRevision))
                    throw new IllegalStateException("Water redo did not reapply relocation");
                editorProject.undoWaterEdit();
                if(!model.document().revision().equals(smokeWaterUndoRevision))
                    throw new IllegalStateException("Second water undo failed");
            }
            if(frames==74){
                if(ocean.authoredTriangles()!=4||ocean.lastAuthoredDraws()<1)
                    throw new IllegalStateException("Undone square water not visible in GL scene");
                int[] undone=oceanSamplePixels();
                if(smokeWaterMovedPixels==null||
                   undone.length!=smokeWaterMovedPixels.length)
                    throw new IllegalStateException("Missing undone water framebuffer");
                int changed=0;
                for(int i=0;i<undone.length;i++){
                    int a=smokeWaterMovedPixels[i],b=undone[i];
                    int delta=Math.abs(((a>>>16)&255)-((b>>>16)&255))+
                        Math.abs(((a>>>8)&255)-((b>>>8)&255))+
                        Math.abs((a&255)-(b&255));
                    if(delta>40)changed++;
                }
                if(changed<40)throw new IllegalStateException(
                    "Water undo did not restore visibly different GPU geometry: "+changed);
                saveFrame("gpu-standalone-editor-water-undone.png");
                try{
                    editorProject.saveWater();
                    var reopened=new MaleficEditorProject(world).waterDocument();
                    if(!reopened.revision().equals(smokeWaterUndoRevision)||
                       reopened.placements().size()!=1||
                       !reopened.placements().get(0).id().equals(smokeWater)||
                       Math.abs(reopened.placements().get(0).x()-69)>.0001||
                       Math.abs(reopened.placements().get(0).z()-65)>.0001)
                        throw new IllegalStateException("Undone water did not save/reopen");
                    editorProject.reloadWater();
                    if(!editorProject.waterDocument().revision().equals(smokeWaterUndoRevision))
                        throw new IllegalStateException("Undone water not published after reload");
                }catch(java.io.IOException bad){
                    throw new IllegalStateException("Undo water save/reopen failed",bad);
                }
                System.out.println("PASS LIVE_WATER_EDITOR_GPU_UNDO water="+smokeWater+
                    " revision="+smokeWaterUndoRevision+
                    " undoneFramebufferChanged="+changed);
            }
            if(frames==76){
                // Native camera-copy action creates independent authored geometry
                // through the SDK, leaving the existing selected body intact.
                var model=editorProject.water();
                model.select(List.of(smokeWater));
                var source=model.selected().get(0);
                String before=model.document().revision();
                boolean rejected=false;
                try{editorProject.duplicateSelectedWaterTo(Double.NaN,62);}
                catch(IllegalArgumentException expected){rejected=true;}
                if(!rejected||!model.document().revision().equals(before))
                    throw new IllegalStateException("Invalid water copy mutated document");
                model.select(List.of());
                rejected=false;
                try{editorProject.duplicateSelectedWaterTo(65.5,62);}
                catch(IllegalStateException expected){rejected=true;}
                if(!rejected||!model.document().revision().equals(before))
                    throw new IllegalStateException("Copy without selected water was accepted");
                model.select(List.of(smokeWater));
                String copy=editorProject.duplicateSelectedWaterTo(65.5,62);
                var placed=model.document().placements();
                if(placed.size()!=2||!placed.get(0).equals(source)||
                   !placed.get(1).id().equals(copy)||copy.equals(smokeWater)||
                   Math.abs(placed.get(1).x()-65.5)>.0001||
                   Math.abs(placed.get(1).z()-62)>.0001||
                   placed.get(1).y()!=source.y()||
                   placed.get(1).width()!=source.width()||
                   placed.get(1).depth()!=source.depth()||
                   placed.get(1).yaw()!=source.yaw()||
                   placed.get(1).shape()!=source.shape()||
                   !placed.get(1).settings().equals(source.settings())||
                   model.document().revision().equals(before))
                    throw new IllegalStateException("Water copy lost independent identity or settings");
            }
            if(frames==80){
                if(ocean.authoredTriangles()!=8||ocean.lastAuthoredDraws()<1)
                    throw new IllegalStateException("Camera-copied water not visible in GPU scene");
                saveFrame("gpu-standalone-editor-water-copied.png");
                editorProject.undoWaterEdit();
                if(editorProject.waterDocument().placements().size()!=1||
                   !editorProject.waterDocument().revision().equals(smokeWaterUndoRevision))
                    throw new IllegalStateException("Camera water copy did not undo");
            }
            if(frames==83){
                if(ocean.authoredTriangles()!=4||ocean.lastAuthoredDraws()<1)
                    throw new IllegalStateException("Undone water copy remained in GPU mesh");
                saveFrame("gpu-standalone-editor-water-copy-undone.png");
                editorProject.redoWaterEdit();
                var restored=editorProject.waterDocument().placements();
                if(restored.size()!=2||!restored.get(0).id().equals(smokeWater)||
                   restored.get(0).equals(restored.get(1)))
                    throw new IllegalStateException("Redo failed to restore camera copy");
                try{
                    String revision=editorProject.waterDocument().revision();
                    editorProject.saveWater();
                    var reopened=new MaleficEditorProject(world).waterDocument();
                    if(reopened.placements().size()!=2||
                       !reopened.revision().equals(revision)||
                       !reopened.placements().equals(restored))
                        throw new IllegalStateException("Copied water failed saved document reopen");
                    editorProject.reloadWater();
                    if(!editorProject.waterDocument().revision().equals(revision))
                        throw new IllegalStateException("Copied water not published after reload");
                }catch(java.io.IOException bad){
                    throw new IllegalStateException("Copied water save/reopen failed",bad);
                }
                System.out.println("PASS LIVE_WATER_EDITOR_GPU_COPY original="+smokeWater+
                    " copy="+restored.get(1).id()+" triangles=8 savedBodies=2");
            }
            if(frames==86){
                if(menu.sourcedDraws()<20)
                    throw new IllegalStateException("Editor GPU UI lacks original PSX skin");
                System.out.println("PASS PSX_HORROR_UI_EDITOR_RENDER source="+
                    PsxHorrorUiSource.SHA256+" sourcedDraws="+menu.sourcedDraws());
                if(!models.containsKey(editorProject.get(smokeObject).model()))
                    throw new IllegalStateException("Editor-authored mesh never reached OpenGL");
                if(ocean.authoredTriangles()!=8||ocean.lastAuthoredDraws()<1)
                    throw new IllegalStateException(
                        "Reloaded source and copied water polygons never reached live GPU scene");
                saveFrame("gpu-standalone-editor-live-viewport.png");
                System.out.println("PASS LIVE_WATER_EDITOR_GPU_DOCUMENT seed="+seed+
                    " water="+smokeWater+
                    " triangles="+ocean.authoredTriangles()+
                    " visibleBodies="+ocean.lastAuthoredDraws()+
                    " saved="+editorProject.waterDocumentPath());
                System.out.println("PASS EXTERNAL_EDITOR_KIT_GPU_IMPORT seed="+seed+
                    " adapter="+editorProject.id()+
                    " saved="+editorProject.documentPath()+
                    " nodes="+editorProject.hierarchy().size()+
                    " palette="+editorProject.assets().size()+
                    " activeModels="+visibleInstances);
            }
            if(frames==87){
                // The earlier editor assertions have finished. Replace only
                // this isolated smoke fixture, not any game/host document.
                var model=editorProject.water();
                model.select(model.document().placements().stream()
                    .map(dev.mrcalzon.water.WaterPlacement::id).toList());
                model.deleteSelected();
                editorRoofWaterLevel=vista.sample(66,66).elevation()+1.5;
                editorRoofWaterId=model.add(66,editorRoofWaterLevel,66,32,32);
                try{
                    editorProject.saveWater();
                    var saved=new MaleficEditorProject(world).waterDocument();
                    var bodies=saved.placements();
                    if(bodies.size()!=1||!bodies.get(0).id().equals(editorRoofWaterId)||
                       bodies.get(0).shape()!=
                           dev.mrcalzon.water.WaterPlacement.Shape.SQUARE||
                       bodies.get(0).width()!=32||bodies.get(0).depth()!=32||
                       !saved.revision().equals(model.document().revision()))
                        throw new IllegalStateException("Authored polygon did not persist");
                    editorProject.reloadWater();
                }catch(java.io.IOException ex){
                    throw new IllegalStateException("Authored water reload failed",ex);
                }
                x=66;y=66;cameraHeight=editorRoofWaterLevel+68;
                heading=.24;cameraPitch=-1.52;visualDistance=240;
                editorRoofWaterOff=true;
                editorRoofRefractionOff=true;
            }
            if(frames==96){
                if(ocean.authoredTriangles()!=0)
                    throw new IllegalStateException("Proof baseline drew water");
                editorRoofBaselinePixels=oceanSamplePixels();
                editorRoofDepth=editorOpaqueDepth();
                saveFrame("gpu-editor-authored-roof-no-water.png");
                editorRoofWaterOff=false;
            }
            if(frames==105){
                if(ocean.authoredTriangles()!=4||ocean.lastAuthoredDraws()<1)
                    throw new IllegalStateException("Saved water square not rendered");
                int[] now=oceanSamplePixels();
                if(editorRoofBaselinePixels==null||editorRoofDepth==null||
                   editorRoofBaselinePixels.length!=now.length)
                    throw new IllegalStateException("Missing paired GPU evidence");
                int exposed=0,blocked=0,exposedChanged=0,blockedChanged=0;
                int index=0;
                for(int py=36;py<HEIGHT-36;py+=4)
                    for(int px=8;px<renderWidth-8;px+=4){
                        int before=editorRoofBaselinePixels[index],after=now[index++];
                        float nx=2f*(px+.5f)/renderWidth-1f;
                        float ny=2f*(py+.5f)/HEIGHT-1f;
                        Vector3 ray=new Vector3(nx,ny,-1)
                            .prj(camera.invProjectionView)
                            .sub(camera.position).nor();
                        if(ray.y>=-.001f)continue;
                        double t=(editorRoofWaterLevel-camera.position.y)/ray.y;
                        if(t<=0)continue;
                        double wx=camera.position.x+ray.x*t;
                        double wz=camera.position.z+ray.z*t;
                        // Exclude authored polygon fringe and the HUD bands.
                        if(Math.abs(wx-66)>14||Math.abs(wz-66)>14)continue;
                        float opaque=editorRoofDepth.get(py*renderWidth+px);
                        if(!Float.isFinite(opaque)||opaque<=0||opaque>1)continue;
                        float waterDepth=(new Vector3((float)wx,
                            (float)editorRoofWaterLevel,(float)wz)
                            .prj(camera.combined).z+1f)*.5f;
                        int rgb=Math.abs(((before>>>24)&255)-((after>>>24)&255))+
                            Math.abs(((before>>>16)&255)-((after>>>16)&255))+
                            Math.abs(((before>>>8)&255)-((after>>>8)&255));
                        if(opaque-waterDepth>0.000009f){
                            exposed++;if(rgb>36)exposedChanged++;
                        }else if(waterDepth-opaque>0.000009f){
                            blocked++;if(rgb>36)blockedChanged++;
                        }
                    }
                System.out.println("AUTHORED_WATER_DEPTH_COUNTS"+
                    " exposedChanged="+exposedChanged+"/"+exposed+
                    " roofBlockedChanged="+blockedChanged+"/"+blocked);
                if(exposed<35||blocked<35||exposedChanged<35||
                   blockedChanged>Math.max(5,blocked/40))
                    throw new IllegalStateException(
                        "Author water failed positive/negative real GL depth control");
                saveFrame("gpu-editor-authored-roof-with-water.png");
                System.out.println("PASS AUTHORED_WATER_ROOF_OCCLUSION"+
                    " seed="+seed+" water="+editorRoofWaterId+
                    " exposedChanged="+exposedChanged+"/"+exposed+
                    " roofBlockedChanged="+blockedChanged+"/"+blocked+
                    " persistedRevision="+editorProject.waterDocument().revision());
                editorRoofUnrefractedPixels=now;
                editorRoofRefractionOff=false;
            }
            if(frames==106){
                int[] refracted=oceanSamplePixels();
                if(editorRoofUnrefractedPixels==null||
                   editorRoofUnrefractedPixels.length!=refracted.length)
                    throw new IllegalStateException("Missing matched un-refracted GPU water");
                int index=0,wet=0,wetChanged=0,roof=0,roofChanged=0;
                for(int py=36;py<HEIGHT-36;py+=4)
                    for(int px=8;px<renderWidth-8;px+=4){
                        int old=editorRoofUnrefractedPixels[index];
                        int rgb=refracted[index++];
                        float nx=2f*(px+.5f)/renderWidth-1f;
                        float ny=2f*(py+.5f)/HEIGHT-1f;
                        Vector3 ray=new Vector3(nx,ny,-1)
                            .prj(camera.invProjectionView).sub(camera.position).nor();
                        if(ray.y>=-.001f)continue;
                        double t=(editorRoofWaterLevel-camera.position.y)/ray.y;
                        if(t<=0)continue;
                        double wx=camera.position.x+ray.x*t;
                        double wz=camera.position.z+ray.z*t;
                        if(Math.abs(wx-66)>14||Math.abs(wz-66)>14)continue;
                        float opaque=editorRoofDepth.get(py*renderWidth+px);
                        float waterDepth=(new Vector3((float)wx,
                            (float)editorRoofWaterLevel,(float)wz)
                            .prj(camera.combined).z+1f)*.5f;
                        int delta=Math.abs(((old>>>24)&255)-((rgb>>>24)&255))+
                            Math.abs(((old>>>16)&255)-((rgb>>>16)&255))+
                            Math.abs(((old>>>8)&255)-((rgb>>>8)&255));
                        if(opaque-waterDepth>.000009f){
                            wet++;if(delta>8)wetChanged++;
                        }else if(waterDepth-opaque>.000009f){
                            roof++;if(delta>8)roofChanged++;
                        }
                    }
                // Save actual GPU evidence even on failure; assertion remains
                // mandatory and no test gate is relaxed.
                saveFrame("gpu-editor-authored-roof-refracted.png");
                System.out.println("AUTHORED_WATER_REFRACTION_COUNTS wet="+
                    wetChanged+"/"+wet+" roof="+roofChanged+"/"+roof);
                if(wet<35||roof<35||wetChanged<8||roofChanged>Math.max(3,roof/40))
                    throw new IllegalStateException("Opaque-depth water refraction positive/roof-negative mismatch wet="+
                        wetChanged+"/"+wet+" roof="+roofChanged+"/"+roof);
                System.out.println("PASS AUTHORED_WATER_DEPTH_REFRACTION"+
                    " wetChanged="+wetChanged+"/"+wet+
                    " roofBlockedChanged="+roofChanged+"/"+roof+
                    " sameCamera=true sameWaveTime=true");
                framebuffer.end();Gdx.app.exit();return;
            }
        }
        if(playSmoke&&weatherMaterialProof){
            frames++;
            if(frames==12){
                MaleficVeil.GpuFrame f=gameplay.gpuFrame();
                if(f==null||f.rain()>.01||f.snow()>.01)
                    throw new IllegalStateException("Weather proof did not start clear");
                weatherClearPixels=oceanSamplePixels();
                weatherFullClearPixels=readWeatherProbePixels();
                saveFrame("gpu-weather-material-clear.png");
                weatherVisibilityMask=weatherSceneVisibilityMask();
                weatherCoveredClearPixels=weatherMaterialProbe(true,
                    "gpu-weather-material-sheltered-clear.png");
                weatherOpenClearPixels=weatherMaterialProbe(false,
                    "gpu-weather-material-exposed-clear.png");
                try{
                    javax.swing.SwingUtilities.invokeAndWait(
                        ()->gameplay.gpuSmokeWeatherPreset("HEAVY_RAIN"));
                }catch(Exception ex){throw new IllegalStateException("Rain test transition",ex);}
            }else if(frames==50){
                MaleficVeil.GpuFrame f=gameplay.gpuFrame();
                if(f==null||f.rain()<.1||!f.weatherPreset().equals("HEAVY_RAIN"))
                    throw new IllegalStateException("Missing authoritative rain: "+f);
                saveFrame("gpu-weather-material-rain.png");
                verifyWeatherScenePixels(weatherFullClearPixels,readWeatherProbePixels(),
                    weatherVisibilityMask,"HEAVY_RAIN");
                int sheltered=assertWeatherMaterialPixels(weatherCoveredClearPixels,
                    weatherMaterialProbe(true,"gpu-weather-material-sheltered-rain.png"),
                    true,"HEAVY_RAIN");
                int exposed=assertWeatherMaterialPixels(weatherOpenClearPixels,
                    weatherMaterialProbe(false,"gpu-weather-material-exposed-rain.png"),
                    false,"HEAVY_RAIN");
                System.out.println("PASS GPU_WEATHER_MATERIAL_SHELTER hostPreset=HEAVY_RAIN"+
                    " shelteredChangedPixels="+sheltered+" exposedChangedPixels="+exposed);
                try{
                    javax.swing.SwingUtilities.invokeAndWait(
                        ()->gameplay.gpuSmokeWeatherPreset("SNOW"));
                }catch(Exception ex){throw new IllegalStateException("Snow test transition",ex);}
            }else if(frames==88){
                MaleficVeil.GpuFrame f=gameplay.gpuFrame();
                if(f==null||f.snow()<.1||!f.weatherPreset().equals("SNOW"))
                    throw new IllegalStateException("Missing authoritative snow: "+f);
                int[] now=oceanSamplePixels();
                if(weatherClearPixels==null||now.length!=weatherClearPixels.length)
                    throw new IllegalStateException("Missing paired GL readback");
                int changed=0;
                for(int i=0;i<now.length;i++)
                    if(presentationRgbDistance(now[i],weatherClearPixels[i])>24)changed++;
                if(changed<80)
                    throw new IllegalStateException("GPU snow not visible: "+changed);
                saveFrame("gpu-weather-material-snow.png");
                verifyWeatherScenePixels(weatherFullClearPixels,readWeatherProbePixels(),
                    weatherVisibilityMask,"SNOW");
                int sheltered=assertWeatherMaterialPixels(weatherCoveredClearPixels,
                    weatherMaterialProbe(true,"gpu-weather-material-sheltered-snow.png"),
                    true,"SNOW");
                int exposed=assertWeatherMaterialPixels(weatherOpenClearPixels,
                    weatherMaterialProbe(false,"gpu-weather-material-exposed-snow.png"),
                    false,"SNOW");
                System.out.println("PASS GPU_WEATHER_MATERIAL_SHELTER hostPreset=SNOW"+
                    " shelteredChangedPixels="+sheltered+" exposedChangedPixels="+exposed);
                System.out.println("PASS GPU_WEATHER_MATERIAL hostPreset="+f.weatherPreset()+
                    " snow="+f.snow()+" sourceRoofs="+roofExposure.roofCount()+
                    " changedPixels="+changed+" samples="+now.length);
                framebuffer.end();Gdx.app.exit();return;
            }
        }else if(playSmoke&&vehicleCabProof){
            frames++;
            if(frames==1)prepareTruckProof(0,false,0);
            if(frames==6){
                checkTruckProof("truck-green",false);
                saveFrame("gpu-truck-green-driver.png");
                cabProofGlassPixels=readWeatherProbePixels();
                cabProofWithoutGlass=true;
            }
            if(frames==7){
                int[] bare=readWeatherProbePixels();
                int changed=0;
                for(int i=0;i<bare.length;i++)
                    if(presentationRgbDistance(cabProofGlassPixels[i],bare[i])>9)changed++;
                if(changed<100)
                    throw new IllegalStateException("Truck glass did not blend over the outdoor view: "+changed);
                System.out.println("PASS GPU_TRUCK_GLASS_DEPTH_BLEND changedPixels="+changed);
                cabProofWithoutGlass=false;
                prepareTruckProof(1,true,0);
            }
            if(frames==12){
                checkTruckProof("truck-grey",true);
                saveFrame("gpu-truck-grey-loaded-driver.png");
                prepareTruckProof(1,true,1.17);
            }
            if(frames==17){
                checkTruckProof("truck-grey",true);
                saveFrame("gpu-truck-grey-loaded-side-window.png");
                System.out.println("PASS GPU_TRUCK_DRIVER_VIEW realLoadedAndUnloadedCab=true");
                framebuffer.end();Gdx.app.exit();return;
            }
        }else if(playSmoke){
            frames++;
            if(frames==4){
                MaleficVeil.GpuFrame f=gameplay.gpuFrame();
                if(f==null)throw new IllegalStateException("Game never published authoritative snapshot");
                smokeStartingAmmo=f.pistolClip();
                gameplay.gpuKey(KeyEvent.VK_W,true);
            }
            if(frames==26){
                gameplay.gpuKey(KeyEvent.VK_W,false);
                gameplay.gpuFire();
            }
            if(frames==28)gameplay.gpuHoldFire(true,false);
            if(frames==44)gameplay.gpuHoldFire(false,false);
            if(frames==50)gameplay.gpuFire(true); // secondary fire, host-validated

            if(frames==60){
                if(menu.sourcedDraws()<20)
                    throw new IllegalStateException("Gameplay HUD did not render original UI skin");
                System.out.println("PASS PSX_HORROR_UI_GAMEPLAY_RENDER source="+
                    PsxHorrorUiSource.SHA256+" sourcedDraws="+menu.sourcedDraws());
                saveFrame("gpu-live-play-shipped-client.png");
                MaleficVeil.GpuFrame f=gameplay.gpuFrame();
                if(f==null||f.pistolClip()>=smokeStartingAmmo)
                    throw new IllegalStateException("GPU live input did not fire authoritative weapon");
                System.out.println("PASS GPU_LIVE_PLAY_REAL_GAME seed="+seed+
                    " hp="+f.health()+" ammo="+f.pistolClip()+
                    " initialAmmo="+smokeStartingAmmo+" pos="+f.x()+","+f.z()+
                    " entities="+f.dynamic().size());
                framebuffer.end();Gdx.app.exit();return;
            }
        }
        if(smoke){
            frames++;
            if(frames==12){
                saveFrame("gpu-kenney-city.png");
                worldTimeMs=0;
            }else if(frames==24){
                saveFrame("gpu-kenney-night.png");
                menu.showMain();
            }else if(frames==36){
                if(menu.sourcedDraws()<5)
                    throw new IllegalStateException("Source PSX Horror UI menu not drawn");
                System.out.println("PASS PSX_HORROR_UI_MENU_RENDER source="+
                    PsxHorrorUiSource.SHA256+" sourcedDraws="+menu.sourcedDraws());
                saveFrame("gpu-psx-menu.png");
                menu.showRunning();
                heading=Math.PI*1.25;
                visualDistance=65;
                worldTimeMs=WorldDayNight.DAY_MS/2;
            }else if(frames==48){
                saveFrame("gpu-continental-edge.png");
                viewPlacedModel("truck-");
            }else if(frames==60){
                saveFrame("gpu-kenney-vehicles.png");
                viewPlacedModel("ggbot-");
            }else if(frames==72){
                // Actual in-world GGBot car, not a disconnected showroom proxy.
                saveFrame("gpu-ggbot-city-cars.png");
                viewPlacedModel("tree-");
            }else if(frames==84){
                saveFrame("gpu-kenney-foliage.png");
                framebuffer.end();
                Gdx.app.exit();
                return;
            }
        }
        framebuffer.end();
        Gdx.gl.glDisable(GL20.GL_DEPTH_TEST);
        Gdx.gl.glClearColor(0,0,0,1);
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT);
        sprites.setProjectionMatrix(new Matrix4().setToOrtho2D(0,0,
            Gdx.graphics.getWidth(),Gdx.graphics.getHeight()));
        sprites.begin();
        // A FrameBuffer color texture has OpenGL's bottom-left origin.
        // SpriteBatch's ordinary Texture draw uses v=1 at the bottom; that
        // vertically inverts the whole composited city AND in-FBO menus.
        // Present the offscreen pixels with bottom-left mapped to bottom-left.
        sprites.draw(framebuffer.getColorBufferTexture(),0,0,
            Gdx.graphics.getWidth(),Gdx.graphics.getHeight(),0,0,1,1);
        sprites.end();
    }

    /**
     * Tests the actual default-framebuffer image, not just an offscreen FBO
     * screenshot. In particular catches a vertically inverted desktop launch
     * even when the source screenshot/gallery smoke tests all pass.
     */
    void assertScreenOrientation(){
        if(framebuffer==null)throw new IllegalStateException("No rendered framebuffer");
        int screenWidth=Gdx.graphics.getBackBufferWidth();
        int screenHeight=Gdx.graphics.getBackBufferHeight();
        Pixmap presented=Pixmap.createFromFrameBuffer(0,0,screenWidth,screenHeight);
        Pixmap source=null;
        try{
            framebuffer.begin();
            try{source=Pixmap.createFromFrameBuffer(0,0,renderWidth,HEIGHT);}
            finally{framebuffer.end();}
            long uprightDifference=0,upsideDownDifference=0;
            int sampled=0;
            for(int sy=22;sy<HEIGHT-22;sy+=29){
                for(int sx=22;sx<renderWidth-22;sx+=31){
                    int dx=Math.min(screenWidth-1,
                        (int)((sx+.5)*screenWidth/renderWidth));
                    int dy=Math.min(screenHeight-1,
                        (int)((sy+.5)*screenHeight/HEIGHT));
                    int actual=presented.getPixel(dx,dy);
                    uprightDifference+=presentationRgbDistance(actual,source.getPixel(sx,sy));
                    upsideDownDifference+=presentationRgbDistance(
                        actual,source.getPixel(sx,HEIGHT-1-sy));
                    sampled++;
                }
            }
            // The same composed pixels must match the visible screen much
            // more closely upright than when mirrored vertically.
            if(upsideDownDifference<=uprightDifference*1.4+500)
                throw new IllegalStateException("Desktop GPU presentation is upside down"+
                    " uprightDifference="+uprightDifference+
                    " invertedDifference="+upsideDownDifference+" samples="+sampled);
            System.out.println("PASS GPU_FRAME_PRESENTATION_ORIENTATION"+
                " screen="+screenWidth+"x"+screenHeight+
                " uprightDifference="+uprightDifference+
                " invertedDifference="+upsideDownDifference+" samples="+sampled);
        }finally{
            if(source!=null)source.dispose();
            presented.dispose();
        }
    }
    private static int presentationRgbDistance(int a,int b){
        return Math.abs(((a>>>24)&255)-((b>>>24)&255))+
            Math.abs(((a>>>16)&255)-((b>>>16)&255))+
            Math.abs(((a>>>8)&255)-((b>>>8)&255));
    }

    /** Post-opaque GPU weather uses the host-synchronized weather state,
     * not a second random climate system. UI/menu panels draw over it. */
    private void renderGpuWeather(SpriteBatch sprites,MaleficVeil.GpuFrame frame){
        if(weatherPixel==null)return;
        float rain=(float)Math.max(0,Math.min(1,frame.rain()));
        float snow=(float)Math.max(0,Math.min(1,frame.snow()));
        int rainCount=(int)(rain*170),snowCount=(int)(snow*115);
        for(int i=0;i<rainCount;i++){
            int h=i*198491317+(frames/2)*1103515245;
            float px=(h&0x7fffffff)%renderWidth;
            float py=((h>>>7)&0x7fffffff)%HEIGHT;
            sprites.setColor(.71f,.80f,.88f,.17f+rain*.42f);
            sprites.draw(weatherPixel,px,py,1f,6f+rain*7f);
        }
        for(int i=0;i<snowCount;i++){
            int h=i*160481183+(frames/5)*734287;
            float px=(h&0x7fffffff)%renderWidth;
            float py=((h>>>6)&0x7fffffff)%HEIGHT;
            sprites.setColor(.86f,.91f,.96f,.35f+snow*.35f);
            sprites.draw(weatherPixel,px,py,2f,2f);
        }
        float flash=(float)Math.max(0,Math.min(.58,frame.flash()*.58));
        if(flash>0){
            sprites.setColor(.90f,.94f,1f,flash);
            sprites.draw(weatherPixel,0,0,renderWidth,HEIGHT);
        }
        sprites.setColor(1,1,1,1);
    }
    @Override public void dispose() {
        if(gameplayMenu!=null)gameplayMenu.dispose();
        for(List<GpuModel> groups:models.values())for(GpuModel model:groups)model.mesh.dispose();
        models.clear();
        for(Texture texture:materialTextures.values())texture.dispose();
        materialTextures.clear();
        if(shader!=null)shader.dispose();
        if(framebuffer!=null)framebuffer.dispose();
        if(sprites!=null)sprites.dispose();
        if(menu!=null)menu.close();
        else if(font!=null)font.dispose();
        if(skybox!=null)skybox.close();
        if(Gdx.input!=null)Gdx.input.setCursorCatched(false);
        if(terrain!=null)terrain.close();
        if(ocean!=null)ocean.close();
        if(weatherPixel!=null)weatherPixel.dispose();
        if(editorDock!=null)editorDock.close();
        if(cityMapTexture!=null)cityMapTexture.dispose();
        if(continentMapTexture!=null)continentMapTexture.dispose();
        if(gameplay!=null)gameplay.gpuShutdown();
    }
}