package veil;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.imageio.ImageIO;

/** Independent binary fixture exercises hierarchical skinning and shared renderer pose selection. */
public final class SkinGlbTest {
    private static final float EPSILON = .0001f;

    public static void main(String[] args) throws Exception {
        var library = check(fixture(false,"valid"),.25f);
        check(fixture(true,"valid"),64/255f);
        for (String error : List.of("weight","joint","bounds","duplicate","unclosed"))
            reject(error);
        if (args.length>0) {
            var real = SkinGlb.read(Files.readAllBytes(Path.of(args[0])));
            library = ActorAnimation.precompute("selected-psx-warden",real);
            var bind = library.bindPose().mesh();
            String texture = bind.surfaces().get(0).texture();
            var atlas=bind.textureImage(texture);
            double minFoot=Double.POSITIVE_INFINITY, maxFoot=Double.NEGATIVE_INFINITY;
            for (var clip : PlayerMotion.Clip.values()) for (var pose : library.frames(clip)) {
                minFoot=Math.min(minFoot,pose.mesh().bounds()[1]);
                maxFoot=Math.max(maxFoot,pose.mesh().bounds()[1]);
            }
            System.out.println("PASS selected weighted asset mesh="+bind.triangleCount()+
                ", atlas="+atlas.getWidth()+"x"+atlas.getHeight()+", bind="+Arrays.toString(bind.bounds())+
                ", animated lowest vertices="+minFoot+".."+maxFoot);
        }
        System.out.println("PASS SkinGlbTest: weighted inverse bind, hierarchy, quaternion interpolation, UVs,"
            +" bounded input and "+(1+library.frames(PlayerMotion.Clip.IDLE).size()+
            library.frames(PlayerMotion.Clip.WALK).size())+" shared poses");
    }

    private static ActorAnimation check(byte[] file, float rootWeight) throws Exception {
        var skin = SkinGlb.read(file);
        var bind = skin.pose("",0);
        var vertex=bind.triangles().get(0);
        close(vertex.cx(),.05,"Bind X cancels translated parent, inverse bind and mesh placement");
        close(vertex.cy(),1.79,"Bind Y");
        close(vertex.cz(),-.14,"Native -Z stays -Z");

        var half = skin.pose("walk",.5).triangles().get(0);
        // Parent translated by +.04. The child rotates 90 degrees around Y
        // at bone pivot (.10,1,0), then the two contributions are blended.
        close(half.cx(), .09*rootWeight, "Combined inherited motion, inverse bind and skin weights");
        close(half.cy(), 1.79, "Y-axis rotation preserves height");
        close(half.cz(), -.14*rootWeight+.05*(1-rootWeight), "Child's rotated forward offset");

        var quarter=skin.pose("walk",.25).triangles().get(0);
        double y45=Math.sqrt(.5);
        close(quarter.cx(), .12-.05*rootWeight+(-.05-.14)*y45*(1-rootWeight),
            "Quaternion interpolation at a non-key sample");
        close(quarter.cz(), -.14*rootWeight+(.05-.14)*y45*(1-rootWeight),
            "Interpolated bone rotation retains both signed axes");
        var step = skin.pose("idle",.25).triangles().get(0);
        close(quarter.cx()-step.cx(),.02,"Parent STEP channel stays at previous key");

        var library=ActorAnimation.precompute("selected-warden",skin);
        var selected=library.pose(new PlayerMotion(PlayerMotion.Clip.WALK,128));
        check(selected.modelId().equals("selected-warden-walk-6") &&
            selected==library.frames(PlayerMotion.Clip.WALK).get(6) && library.pose(null)==library.bindPose(),
            "Host phase maps to a shared immutable frame");
        var original=bind.surfaces().get(0);
        var posed=selected.mesh().surfaces().get(0);
        check(original.texture()!=null && original.texture().equals(posed.texture()) &&
            original.au()==posed.au() && original.av()==posed.av() &&
            original.bu()==posed.bu() && original.bv()==posed.bv() &&
            original.cu()==posed.cu() && original.cv()==posed.cv() &&
            original.tintRgb()==posed.tintRgb() && original.alphaMode()==posed.alphaMode() &&
            Arrays.equals(bind.textureBytes(original.texture()),selected.mesh().textureBytes(posed.texture())),
            "Deformation preserves original UVs, material and embedded atlas");
        return library;
    }

    private static void reject(String error) throws Exception {
        try {
            ActorAnimation.precompute("test",SkinGlb.read(fixture(false,error)));
            throw new AssertionError("Invalid weighted rig was accepted: "+error);
        } catch (IOException expected) {
            String reason = switch (error) {
                case "weight" -> "weights do not sum";
                case "joint" -> "out of range";
                case "bounds" -> "outside its buffer view";
                case "duplicate" -> "Duplicate";
                case "unclosed" -> "does not close its loop";
                default -> throw new AssertionError("Unknown fixture mutation");
            };
            check(expected.getMessage().contains(reason), "Wrong rejection for "+error+": "+expected);
        }
    }

    private static byte[] fixture(boolean packed, String error) throws Exception {
        var bin = new Content();
        bin.floats(0,0,0, .10f,.95f,-.02f, .05f,1.79f,-.14f, -.13f,.91f,-.08f);
        bin.floats(0,0, 1,0, 1,1, 0,1);
        bin.bytes(0,0,0,0, 0,0,0,0, 0,error.equals("joint")?2:1,0,0, 0,1,0,0);
        if (packed) bin.bytes(255,0,0,0, 255,0,0,0, 64,191,0,0, 0,255,0,0);
        else bin.floats(1,0,0,0, 1,0,0,0, .25f,error.equals("weight")?.10f:.75f,0,0, 0,1,0,0);
        bin.bytes(0,1,2,1,3,2);
        bin.floats(1,0,0,0, 0,1,0,0, 0,0,1,0, -.1f,-.5f,0,1,
                   1,0,0,0, 0,1,0,0, 0,0,1,0, -.1f,-1,0,1);
        bin.floats(0,.5f,1);
        bin.floats(.1f,0,0, .14f,0,0, error.equals("unclosed")?.15f:.1f,0,0);
        float h=(float)Math.sqrt(.5);
        bin.floats(0,0,0,1, 0,h,0,h, 0,0,0,1);
        var bi = new BufferedImage(2,2,BufferedImage.TYPE_INT_RGB);
        bi.setRGB(0,0,0x45aa88);
        bi.setRGB(0,1,0x113377);
        var png = new ByteArrayOutputStream();
        ImageIO.write(bi,"PNG",png);
        bin.view(png.toByteArray());
        if (error.equals("bounds")) bin.views.set(2,"{\"buffer\":0,\"byteOffset\":80,\"byteLength\":15}");

        var clip = """
            {"name":"%s","samplers":[
                {"input":6,"output":7,"interpolation":"%s"},{"input":6,"output":8}],
              "channels":[{"sampler":0,"target":{"node":0,"path":"translation"}},
                          {"sampler":1,"target":{"node":2,"path":"rotation"}}%s]}
            """;
        var duplicate = error.equals("duplicate") ? ",{\"sampler\":1,\"target\":{\"node\":2,\"path\":\"rotation\"}}" : "";
        var metadata = """
            {"asset":{"version":"2.0"},"scene":0,"scenes":[{"nodes":[0,3]}],
             "nodes":[{"translation":[0.1,0,0],"children":[1]},
                      {"translation":[0,0.5,0],"children":[2]},
                      {"translation":[0,0.5,0]},
                      {"mesh":0,"skin":0,"translation":[9,0,0]}],
             "skins":[{"joints":[1,2],"skeleton":1,"inverseBindMatrices":5}],
             "buffers":[{"byteLength":%d}],"bufferViews":[%s],
             "accessors":[%s,%s,%s,%s,%s,%s,%s,%s,%s],
             "meshes":[{"primitives":[{"attributes":{"POSITION":0,"TEXCOORD_0":1,"JOINTS_0":2,"WEIGHTS_0":3},
                                   "indices":4,"material":0}]}],
             "materials":[{"pbrMetallicRoughness":{"baseColorTexture":{"index":0}}}],
             "textures":[{"source":0}],"images":[{"bufferView":9,"mimeType":"image/png"}],
             "animations":[%s,%s]}
            """.formatted(bin.data.position(),String.join(",",bin.views),
                accessor(0,5126,4,"VEC3",false),accessor(1,5126,4,"VEC2",false),
                accessor(2,5121,4,"VEC4",false),accessor(3,packed?5121:5126,4,"VEC4",packed),
                accessor(4,5121,6,"SCALAR",false),accessor(5,5126,2,"MAT4",false),
                accessor(6,5126,3,"SCALAR",false),accessor(7,5126,3,"VEC3",false),
                accessor(8,5126,3,"VEC4",false),clip.formatted("idle","STEP",duplicate),
                clip.formatted("walk","LINEAR",""));
        return bin.glb(metadata);
    }

    private static String accessor(int view, int component, int count, String type, boolean normalized) {
        return """
            {"bufferView":%d,"componentType":%d,"count":%d,"type":"%s","normalized":%s}
            """.formatted(view,component,count,type,normalized);
    }

    private static final class Content {
        private final ByteBuffer data = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);
        private final List<String> views = new ArrayList<>();

        void floats(float... values) {
            var buffer = ByteBuffer.allocate(4*values.length).order(ByteOrder.LITTLE_ENDIAN);
            for (float v : values) buffer.putFloat(v);
            view(buffer.array());
        }

        void bytes(int... values) {
            byte[] raw = new byte[values.length];
            for (int i=0;i<raw.length;i++) raw[i]=(byte)values[i];
            view(raw);
        }

        void view(byte[] raw) {
            while (data.position()%4!=0) data.put((byte)0);
            int start=data.position();
            data.put(raw);
            views.add("{\"buffer\":0,\"byteOffset\":"+start+",\"byteLength\":"+raw.length+"}");
        }

        byte[] glb(String metadata) {
            byte[] json=metadata.getBytes(StandardCharsets.UTF_8);
            int jsonLength=(json.length+3)&~3, binLength=(data.position()+3)&~3;
            var file = ByteBuffer.allocate(28+jsonLength+binLength).order(ByteOrder.LITTLE_ENDIAN);
            file.putInt(0x46546c67).putInt(2).putInt(file.capacity()).putInt(jsonLength).putInt(0x4e4f534a);
            file.put(json);
            for (int i=json.length;i<jsonLength;i++) file.put((byte)' ');
            return file.putInt(binLength).putInt(0x004e4942).put(data.array(),0,binLength).array();
        }
    }

    private static void close(double actual,double wanted,String detail) {
        check(Math.abs(actual-wanted)<EPSILON,detail+" wanted="+wanted+" read="+actual);
    }

    private static void check(boolean ok,String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
