package veil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static veil.GlbMesh.get;
import static veil.GlbMesh.list;
import static veil.GlbMesh.obj;

/** Bakes the selected Blender skin into immutable meshes in native glTF metres. */
public final class SkinGlb {
    private static final int MAX_BYTES = 8_000_000;
    private static final int MAX_NODES = 192;
    private static final int MAX_JOINTS = 128;
    private static final int MAX_VERTICES = 16_384;
    private static final int MAX_TRIANGLES = 4096;
    private static final int MAX_KEYS = 512;
    private static final int MAX_TOTAL_KEYS = 32_768;
    private static final int FLOAT = 5126, UBYTE = 5121, USHORT = 5123, UINT = 5125;

    private record Node(int parent, float[] matrix, float[] translation, float[] rotation, float[] scale) {}

    private enum Channel {
        TRANSLATION(3), ROTATION(4), SCALE(3);

        private final int width;

        Channel(int width) { this.width = width; }

        static Channel read(Object name) throws IOException {
            return switch (String.valueOf(name)) {
                case "translation" -> TRANSLATION;
                case "rotation" -> ROTATION;
                case "scale" -> SCALE;
                default -> throw new IOException("Unsupported skin animation channel");
            };
        }
    }

    private record Track(int node, Channel channel, boolean step, float[] time, float[][] values) {
        float[] sample(float seconds) {
            int exact = Arrays.binarySearch(time, seconds);
            if (exact >= 0) return values[exact];
            int right = -1 - exact;
            if (right == 0) return values[0];
            if (right == time.length || step) return values[right-1];
            int left = right-1;
            float alpha = (seconds-time[left])/(time[right]-time[left]);
            float[] a = values[left], b = values[right];
            float wa = 1-alpha, wb = alpha;
            if (channel == Channel.ROTATION) {
                float dot = a[0]*b[0]+a[1]*b[1]+a[2]*b[2]+a[3]*b[3];
                if (Math.abs(dot) < .9995f) {
                    double angle = Math.acos(Math.abs(dot));
                    double sin = Math.sin(angle);
                    wa = (float) (Math.sin((1-alpha)*angle)/sin);
                    wb = (float) (Math.sin(alpha*angle)/sin);
                }
                if (dot < 0) wb = -wb;
            }
            float[] value = new float[channel.width];
            for (int axis=0;axis<value.length;axis++) value[axis] = a[axis]*wa+b[axis]*wb;
            return value;
        }
    }

    private record Clip(float start, float end, List<Track> tracks) {}
    private record Vertex(float[] position, int[] joints, float[] weights) {}
    private record Geometry(List<Vertex> vertices, int[] indices) {}

    private record Access(ByteBuffer bin, int type, boolean normalized, int count, int start, int stride) {
        float floating(int index, int component) throws IOException {
            float value = bin.getFloat(start+index*stride+component*4);
            if (!Float.isFinite(value) || Math.abs(value)>10_000)
                throw new IOException("Nonfinite or unbounded skin accessor value");
            return value;
        }

        int unsigned(int index, int component) {
            int at = start+index*stride+component*bytes(type);
            return switch (type) {
                case UBYTE -> Byte.toUnsignedInt(bin.get(at));
                case USHORT -> Short.toUnsignedInt(bin.getShort(at));
                case UINT -> bin.getInt(at);
                default -> throw new IllegalStateException("Not an unsigned skin accessor");
            };
        }

        float weight(int index, int component) throws IOException {
            return type == FLOAT ? floating(index, component) :
                unsigned(index, component)/(type == UBYTE ? 255f : 65535f);
        }

        float[] floats(int index, int width) throws IOException {
            float[] result = new float[width];
            for (int component=0;component<width;component++) result[component] = floating(index, component);
            return result;
        }
    }

    private static final class Reader {
        final Map<String,Object> root;
        final List<Object> sourceNodes;
        final List<Object> accessors;
        final List<Object> views;
        final ByteBuffer bin;
        final int[] active;
        final List<Node> nodes = new ArrayList<>();
        int skinnedNodes;

        Reader(GlbMesh.Document doc) throws IOException {
            root = doc.root();
            sourceNodes = bounded(root,"nodes",MAX_NODES);
            accessors = bounded(root,"accessors",2048);
            views = bounded(root,"bufferViews",2048);
            bin = ByteBuffer.wrap(doc.bin()).order(ByteOrder.LITTLE_ENDIAN);
            active = new int[sourceNodes.size()];
            Arrays.fill(active,-1);
            var buffers = bounded(root,"buffers",1);
            var buffer = obj(buffers.get(0));
            int size = integer(buffer,"byteLength",-1);
            if (buffer.containsKey("uri") || size < 1 || size > bin.limit() || bin.limit()-size>3)
                throw new IOException("Expected one embedded skin buffer");
            bin.limit(size);
        }

        Access access(int index, String shape, int width, int maxCount) throws IOException {
            var data = obj(get(accessors,index));
            int component = integer(data,"componentType",-1);
            int bytes = bytes(component);
            int count = integer(data,"count",-1);
            if (!shape.equals(data.get("type")) || bytes == 0 || count < 1 || count > maxCount ||
                    data.containsKey("sparse") ||
                    (data.containsKey("normalized") && !(data.get("normalized") instanceof Boolean)))
                throw new IOException("Unsupported skin accessor " + index);
            var view = obj(get(views,integer(data,"bufferView",-1)));
            int begin = integer(view,"byteOffset",0), length = integer(view,"byteLength",-1);
            int offset = integer(data,"byteOffset",0), element = bytes*width;
            int stride = integer(view,"byteStride",element);
            if (integer(view,"buffer",-1)!=0 || begin<0 || length<1 || (long)begin+length>bin.limit()
                    || offset<0 || stride<element || stride>252 || stride%bytes!=0
                    || offset%bytes!=0 || begin%bytes!=0
                    || offset+(long)(count-1)*stride+element>length)
                throw new IOException("Skin accessor extends outside its buffer view");
            return new Access(bin,component,Boolean.TRUE.equals(data.get("normalized")),count,begin+offset,stride);
        }

        void visit(int index, int parent) throws IOException {
            var data = obj(get(sourceNodes,index));
            if (active[index] >= 0) throw new IOException("Repeated or cyclic skin node");
            int local = nodes.size();
            active[index] = local;
            if (data.containsKey("mesh") || data.containsKey("skin")) {
                if (integer(data,"mesh",-1)!=0 || integer(data,"skin",-1)!=0 || ++skinnedNodes!=1)
                    throw new IOException("Expected one visible mesh bound to the selected skin");
            }
            float[] matrix = null;
            if (data.containsKey("matrix")) {
                if (data.containsKey("translation") || data.containsKey("rotation") || data.containsKey("scale"))
                    throw new IOException("Skin node mixes matrix and TRS");
                matrix = vector(data.get("matrix"),16);
                affine(matrix);
            }
            nodes.add(new Node(parent,matrix,
                transform(data,"translation",new float[]{0,0,0}),
                normalize(transform(data,"rotation",new float[]{0,0,0,1})),
                transform(data,"scale",new float[]{1,1,1})));
            for (Object child : list(data.getOrDefault("children",List.of())))
                visit(integer(child),local);
        }

        int activeNode(int source) throws IOException {
            if (source<0 || source>=active.length || active[source]<0)
                throw new IOException("Skin or animation references an inactive node");
            return active[source];
        }

        Geometry readGeometry(Map<String,Object> mesh, int jointCount) throws IOException {
            var vertices = new ArrayList<Vertex>();
            var topology = new ArrayList<Integer>();
            for (Object item : bounded(mesh,"primitives",32)) {
                var primitive = obj(item);
                if (integer(primitive,"mode",4)!=4 || primitive.containsKey("targets"))
                    throw new IOException("Skin requires triangle primitives without morph targets");
                var attr = obj(primitive.get("attributes"));
                if (attr.keySet().stream().anyMatch(k -> (k.startsWith("JOINTS_") && !k.equals("JOINTS_0")) ||
                        (k.startsWith("WEIGHTS_") && !k.equals("WEIGHTS_0"))))
                    throw new IOException("Skin supports four joint influences per vertex");
                var pos = floats(integer(attr,"POSITION",-1),"VEC3",3,MAX_VERTICES);
                var uv = floats(integer(attr,"TEXCOORD_0",-1),"VEC2",2,MAX_VERTICES);
                var joints = access(integer(attr,"JOINTS_0",-1),"VEC4",4,MAX_VERTICES);
                var weights = access(integer(attr,"WEIGHTS_0",-1),"VEC4",4,MAX_VERTICES);
                boolean validWeights = weights.type==FLOAT ? !weights.normalized :
                    jointType(weights.type) && weights.normalized;
                if (!jointType(joints.type) || joints.normalized || joints.count!=pos.count ||
                        weights.count!=pos.count || uv.count!=pos.count || !validWeights ||
                        vertices.size()+pos.count>MAX_VERTICES)
                    throw new IOException("Mismatched skin position, UV, joint or weight accessors");
                int base = vertices.size();
                for (int index=0;index<pos.count;index++) {
                    int[] bone = new int[4];
                    float[] factors = new float[4];
                    float total = 0;
                    for (int i=0;i<4;i++) {
                        bone[i] = joints.unsigned(index,i);
                        factors[i] = weights.weight(index,i);
                        if (bone[i]>=jointCount || factors[i]<0 || factors[i]>1)
                            throw new IOException("Skin joint or weight out of range");
                        total += factors[i];
                    }
                    if (Math.abs(total-1)>.02)
                        throw new IOException("Skin vertex weights do not sum to one");
                    for (int i=0;i<4;i++) factors[i] /= total;
                    uv.floating(index,0);
                    uv.floating(index,1);
                    vertices.add(new Vertex(pos.floats(index,3),bone,factors));
                }
                Access indices = primitive.containsKey("indices") ?
                    access(integer(primitive,"indices",-1),"SCALAR",1,MAX_TRIANGLES*3) : null;
                int count = indices==null ? pos.count : indices.count;
                if (count%3!=0 || topology.size()+count>MAX_TRIANGLES*3 ||
                        (indices!=null && ((!jointType(indices.type) && indices.type!=UINT) || indices.normalized)))
                    throw new IOException("Skin triangle budget or topology exceeded");
                for (int i=0;i<count;i++) {
                    int vertex = indices==null ? i : indices.unsigned(i,0);
                    if (vertex<0 || vertex>=pos.count) throw new IOException("Skin triangle references missing vertex");
                    topology.add(base+vertex);
                }
            }
            return new Geometry(List.copyOf(vertices),topology.stream().mapToInt(Integer::intValue).toArray());
        }

        Access floats(int index, String shape, int width, int maxCount) throws IOException {
            var a = access(index,shape,width,maxCount);
            if (a.type!=FLOAT || a.normalized) throw new IOException("Expected float skin accessor");
            return a;
        }

        Map<String,Clip> clips() throws IOException {
            var clips = new HashMap<String,Clip>();
            int totalKeys = 0;
            for (Object item : bounded(root,"animations",8)) {
                var animation = obj(item);
                if (!(animation.get("name") instanceof String name) || name.isBlank() || name.length()>64)
                    throw new IOException("Invalid skin clip name");
                var samplers = bounded(animation,"samplers",MAX_NODES*3);
                var tracks = new ArrayList<Track>();
                var targets = new HashSet<Integer>();
                float start=Float.POSITIVE_INFINITY, end=Float.NEGATIVE_INFINITY;
                for (Object channel : bounded(animation,"channels",MAX_NODES*3)) {
                    var ch = obj(channel);
                    var target = obj(ch.get("target"));
                    int node = activeNode(integer(target,"node",-1));
                    var path = Channel.read(target.get("path"));
                    if (nodes.get(node).matrix!=null || !targets.add(node*3+path.ordinal()))
                        throw new IOException("Duplicate or non-TRS skin animation target");
                    var sampler = obj(get(samplers,integer(ch,"sampler",-1)));
                    String interpolation = String.valueOf(sampler.getOrDefault("interpolation","LINEAR"));
                    if (!interpolation.equals("LINEAR") && !interpolation.equals("STEP"))
                        throw new IOException("Unsupported skin animation interpolation");
                    var input = floats(integer(sampler,"input",-1),"SCALAR",1,MAX_KEYS);
                    var output = floats(integer(sampler,"output",-1),"VEC"+path.width,path.width,MAX_KEYS);
                    totalKeys += input.count;
                    if (input.count!=output.count || totalKeys>MAX_TOTAL_KEYS)
                        throw new IOException("Mismatched skin animation key count or exceeded sample budget");
                    float[] times = new float[input.count];
                    float[][] values = new float[input.count][];
                    for (int i=0;i<times.length;i++) {
                        times[i] = input.floating(i,0);
                        if (times[i]<0 || times[i]>60 || (i>0 && times[i]<=times[i-1]))
                            throw new IOException("Unsorted or out-of-range skin animation times");
                        values[i] = output.floats(i,path.width);
                        if (path==Channel.ROTATION) normalize(values[i]);
                    }
                    start = Math.min(start,times[0]);
                    end = Math.max(end,times[times.length-1]);
                    tracks.add(new Track(node,path,interpolation.equals("STEP"),times,values));
                }
                if (end<=start || end-start>10 || clips.putIfAbsent(name,new Clip(start,end,List.copyOf(tracks)))!=null)
                    throw new IOException("Empty, overly long or duplicate skin clip");
            }
            return Map.copyOf(clips);
        }
    }

    private final List<Node> nodes;
    private final int[] bones;
    private final float[][] inverseBind;
    private final Map<String,Clip> clips;
    private final Geometry shape;
    private final GlbMesh source;

    private SkinGlb(List<Node> nodes, int[] bones, float[][] inverseBind,
                    Map<String,Clip> clips, Geometry shape, GlbMesh source) {
        this.nodes = List.copyOf(nodes);
        this.bones = bones;
        this.inverseBind = inverseBind;
        this.clips = clips;
        this.shape = shape;
        this.source = source;
    }

    public static SkinGlb read(byte[] bytes) throws IOException {
        checkContainer(bytes);
        var document = GlbMesh.document(bytes);
        var r = new Reader(document);
        var meshes = bounded(r.root,"meshes",1);
        var skins = bounded(r.root,"skins",1);
        var scene = obj(get(bounded(r.root,"scenes",8),integer(r.root,"scene",0)));
        for (Object index : bounded(scene,"nodes",MAX_NODES)) r.visit(integer(index),-1);
        if (r.skinnedNodes!=1) throw new IOException("Missing visible skin mesh");
        var skin = obj(skins.get(0));
        var joints = bounded(skin,"joints",MAX_JOINTS);
        if (skin.containsKey("skeleton")) r.activeNode(integer(skin,"skeleton",-1));
        Access bind = r.floats(integer(skin,"inverseBindMatrices",-1),"MAT4",16,MAX_JOINTS);
        if (bind.count!=joints.size()) throw new IOException("Unpaired skin joints and inverse bind matrices");
        int[] bones = new int[joints.size()];
        float[][] inverseBind = new float[joints.size()][];
        var distinct = new HashSet<Integer>();
        for (int i=0;i<joints.size();i++) {
            bones[i] = r.activeNode(integer(joints.get(i)));
            if (!distinct.add(bones[i])) throw new IOException("Repeated joint in skin");
            inverseBind[i] = bind.floats(i,16);
            affine(inverseBind[i]);
        }
        var shape = r.readGeometry(obj(meshes.get(0)),bones.length);
        var clips = r.clips();
        for (Object image : bounded(r.root,"images",4)) {
            var data = obj(image);
            if (data.containsKey("uri") || !"image/png".equals(data.get("mimeType")))
                throw new IOException("Skin requires an embedded PNG atlas");
        }
        var source = GlbMesh.geometry(document,null,false).get(0);
        if (source.triangleCount()*3!=shape.indices.length ||
                source.surfaces().stream().anyMatch(surface -> surface.texture()==null))
            throw new IOException("Skin topology or atlas differs from its render geometry");
        return new SkinGlb(r.nodes,bones,inverseBind,clips,shape,source);
    }

    /** Sample one clip in [0,1]. An empty clip name requests the source bind pose. */
    public GlbMesh pose(String clipName, double phase) throws IOException {
        if (clipName==null || !Double.isFinite(phase) || phase<0 || phase>1)
            throw new IllegalArgumentException("Invalid source skin phase");
        var clip = clips.get(clipName);
        if (clip==null && !clipName.isEmpty()) throw new IOException("Missing skin clip "+clipName);
        float[][] t=new float[nodes.size()][], q=new float[nodes.size()][], s=new float[nodes.size()][];
        for (int i=0;i<nodes.size();i++) {
            var node = nodes.get(i);
            t[i]=node.translation;
            q[i]=node.rotation;
            s[i]=node.scale;
        }
        if (clip!=null) {
            float second = (float)(clip.start+(clip.end-clip.start)*phase);
            for (var track : clip.tracks) {
                float[] result = track.sample(second);
                switch (track.channel) {
                    case TRANSLATION -> t[track.node]=result;
                    case ROTATION -> q[track.node]=result;
                    case SCALE -> s[track.node]=result;
                }
            }
        }
        float[][] world=new float[nodes.size()][], joint=new float[bones.length][];
        for (int i=0;i<nodes.size();i++) {
            var node = nodes.get(i);
            float[] local = node.matrix==null ? RigidGlb.matrix(t[i],q[i],s[i]) : node.matrix;
            world[i] = node.parent<0 ? local : RigidGlb.multiply(world[node.parent],local);
        }
        // The renderer consumes actor-space triangles. The mesh-node inverse in
        // glTF's local skin equation cancels when the mesh is placed in this space.
        for (int i=0;i<bones.length;i++) joint[i] = RigidGlb.multiply(world[bones[i]],inverseBind[i]);
        float[][] moved = new float[shape.vertices.size()][3];
        for (int i=0;i<moved.length;i++) {
            Vertex vertex = shape.vertices.get(i);
            for (int j=0;j<4;j++) {
                float weight = vertex.weights[j];
                if (weight==0) continue;
                float[] m = joint[vertex.joints[j]], v=vertex.position;
                for (int axis=0;axis<3;axis++)
                    moved[i][axis] += weight*(m[axis]*v[0]+m[axis+4]*v[1]+m[axis+8]*v[2]+m[axis+12]);
            }
            for (float coordinate : moved[i])
                if (!Float.isFinite(coordinate) || Math.abs(coordinate)>10_000)
                    throw new IOException("Skin generated a nonfinite or unbounded posed vertex");
        }
        return source.withPositions(moved,shape.indices);
    }

    private static boolean jointType(int type) { return type==UBYTE || type==USHORT; }

    private static int bytes(int component) {
        return switch (component) {
            case UBYTE -> 1;
            case USHORT -> 2;
            case UINT, FLOAT -> 4;
            default -> 0;
        };
    }

    private static int integer(Map<String,Object> obj,String key,int fallback) throws IOException {
        return obj.containsKey(key) ? integer(obj.get(key)) : fallback;
    }

    private static int integer(Object value) throws IOException {
        if (!(value instanceof Number n) || n.doubleValue()!=n.intValue())
            throw new IOException("Expected an integer in skin metadata");
        return n.intValue();
    }

    private static List<Object> bounded(Map<String,Object> json,String key,int max) throws IOException {
        var values = list(json.get(key));
        if (values.isEmpty() || values.size()>max) throw new IOException("Unsupported skin "+key+" count");
        return values;
    }

    private static float[] transform(Map<String,Object> node,String key,float[] fallback) throws IOException {
        return node.containsKey(key) ? vector(node.get(key),fallback.length) : fallback;
    }

    private static float[] vector(Object value,int width) throws IOException {
        var raw = list(value);
        if (raw.size()!=width) throw new IOException("Unexpected skin transform width");
        float[] vec = new float[width];
        for (int i=0;i<width;i++) {
            vec[i] = GlbMesh.number(raw.get(i));
            if (!Float.isFinite(vec[i]) || Math.abs(vec[i])>10_000)
                throw new IOException("Nonfinite or unbounded skin node transform");
        }
        return vec;
    }

    private static void affine(float[] m) throws IOException {
        if (Math.abs(m[3])>1e-5 || Math.abs(m[7])>1e-5 || Math.abs(m[11])>1e-5 || Math.abs(m[15]-1)>1e-5)
            throw new IOException("Expected an affine skin matrix");
    }

    private static float[] normalize(float[] q) throws IOException {
        double norm = Math.sqrt(q[0]*q[0]+q[1]*q[1]+q[2]*q[2]+q[3]*q[3]);
        if (Math.abs(norm-1)>.02 || !Double.isFinite(norm))
            throw new IOException("Expected a unit skin rotation");
        for (int i=0;i<4;i++) q[i]/=(float)norm;
        return q;
    }

    /** Bound nesting before using the shared recursive GLB metadata parser. */
    private static void checkContainer(byte[] bytes) throws IOException {
        if (bytes==null || bytes.length<28 || bytes.length>MAX_BYTES) throw new IOException("Invalid skin GLB size");
        var bin = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int json = bin.getInt(12);
        if (bin.getInt(16)!=0x4e4f534a || json<2 || json>1_000_000 || json>bytes.length-20)
            throw new IOException("Invalid skin GLB metadata");
        int depth=0;
        boolean literal=false, escaped=false;
        for (int i=20;i<20+json;i++) {
            byte token=bytes[i];
            if (literal) {
                if (escaped) escaped=false;
                else if (token=='\\') escaped=true;
                else if (token=='"') literal=false;
            } else if (token=='"') literal=true;
            else if (token=='{' || token=='[') {
                if (++depth>48) throw new IOException("Excessive skin GLB metadata nesting");
            } else if (token=='}' || token==']') {
                if (--depth<0) throw new IOException("Unbalanced skin GLB metadata");
            }
        }
        if (depth!=0 || literal) throw new IOException("Incomplete skin GLB metadata");
    }
}
