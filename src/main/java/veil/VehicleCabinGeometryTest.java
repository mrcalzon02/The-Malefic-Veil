package veil;

import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/** Proof that the fitted dashboard and wheel are visible below a clear sightline. */
public final class VehicleCabinGeometryTest {
    private static void require(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private record Vec(double x, double y, double z) {
        Vec subtraction(Vec other) { return new Vec(x-other.x, y-other.y, z-other.z); }
        Vec cross(Vec other) { return new Vec(y*other.z-z*other.y, z*other.x-x*other.z, x*other.y-y*other.x); }
        double dot(Vec other) { return x*other.x+y*other.y+z*other.z; }
    }

    private static double distance(GlbMesh.Triangle t, Vec start, Vec direction) {
        Vec a=new Vec(t.ax(),t.ay(),t.az()), b=new Vec(t.bx(),t.by(),t.bz()), c=new Vec(t.cx(),t.cy(),t.cz());
        Vec ab=b.subtraction(a), ac=c.subtraction(a);
        Vec p=direction.cross(ac);
        double determinant=ab.dot(p);
        if (Math.abs(determinant)<1e-12) return Double.POSITIVE_INFINITY;
        Vec offset=start.subtraction(a);
        double u=offset.dot(p)/determinant;
        Vec q=offset.cross(ab);
        double v=direction.dot(q)/determinant;
        double hit=ac.dot(q)/determinant;
        return u>=0 && v>=0 && u+v<=1 && hit>0 ? hit : Double.POSITIVE_INFINITY;
    }

    private static void measure(String source) throws Exception {
        GlbMesh shell=GlbMesh.asset(source), cabin=VehicleCabin.mesh(source);
        float[] hull=shell.bounds(), fitted=cabin.bounds();
        for (int j=0;j<3;j++)
            require(fitted[j]>hull[j] && fitted[j+3]<hull[j+3],"Cab extends outside "+source);
        Vec eye=new Vec(VehicleCabin.EYE_X,VehicleCabin.EYE_HEIGHT,VehicleCabin.EYE_Z);
        int routeSamples=0, blockedDownward=0;
        for(double offset:new double[]{-.22,-.11,0,.11,.22}) {
            for(double rise:new double[]{-.045,0,.045}) {
                Vec direction=new Vec(offset,rise,-1);
                boolean clear=cabin.triangles().stream().noneMatch(t->distance(t,eye,direction)<.4);
                require(clear,"Cab blocks a road sightline at "+source+" "+direction);
                routeSamples++;
            }
            for(double drop:new double[]{-.31,-.51,-.71,-.91}) {
                Vec direction=new Vec(offset,drop,-1);
                if(cabin.triangles().stream().anyMatch(t->distance(t,eye,direction)<.40))
                    blockedDownward++;
            }
        }
        require(blockedDownward>=8,"Dashboard or steering wheel falls out of driver's lower view");
        require(VehicleCabin.mesh(source+"-cargo")==cabin,"Cargo should reuse the exact cab");
        System.out.println("PASS "+source+": "+routeSamples+" clear road sightlines, "
            +blockedDownward+" visible cabin samples, "+cabin.triangleCount()+" triangles");
    }

    private static void writeFaces(Writer out, GlbMesh mesh) throws Exception {
        out.write("[");
        boolean first=true;
        for(var surface:mesh.surfaces()) {
            if(!first) out.write(",");
            first=false;
            var t=surface.triangle();
            String texture=surface.texture()==null?"null":("\""+surface.texture()+"\"");
            out.write(String.format(Locale.ROOT,
                "{\"vertices\":[[%.8f,%.8f,%.8f],[%.8f,%.8f,%.8f],[%.8f,%.8f,%.8f]],"+
                "\"uv\":[[%.7f,%.7f],[%.7f,%.7f],[%.7f,%.7f]],\"srgb\":%d,\"texture\":%s,\"opacity\":%.3f}",
                t.ax(),t.ay(),t.az(),t.bx(),t.by(),t.bz(),t.cx(),t.cy(),t.cz(),
                surface.au(),surface.av(),surface.bu(),surface.bv(),surface.cu(),surface.cv(),
                t.rgb(),texture,surface.opacity()));
        }
        out.write("]");
    }

    private static void dump(Path path) throws Exception {
        Files.createDirectories(path.getParent());
        try(var out=Files.newBufferedWriter(path)) {
            out.write("{\"eye\":["+VehicleCabin.EYE_X+","+VehicleCabin.EYE_HEIGHT+","+VehicleCabin.EYE_Z+
                "],\"cabins\":[");
            boolean first=true;
            for(String exterior:new String[]{"truck-green","truck-grey"}) {
                if(!first) out.write(",");
                first=false;
                out.write("{\"asset\":\""+VehicleCabin.modelId(exterior)+"\",\"exterior\":\""+exterior+"\",\"faces\":");
                writeFaces(out,VehicleCabin.mesh(exterior));
                out.write(",\"body\":");
                writeFaces(out,GlbMesh.asset(exterior));
                out.write(",\"cargo\":");
                writeFaces(out,GlbMesh.asset(exterior+"-cargo"));
                out.write(",\"cargoMount\":{\"offset\":[0,"+TruckView.CARGO_NATIVE_BASE_Y+
                    ","+TruckView.CARGO_NATIVE_CENTER_Z+"],\"scale\":"+TruckView.CARGO_SOURCE_SCALE+"}");
                out.write("}");
            }
            out.write("]}");
        }
    }

    public static void main(String[] args) throws Exception {
        measure("truck-green");
        measure("truck-grey");
        if(args.length==1 && args[0].equals("--dump"))
            dump(Path.of("build/test-visuals/vehicle-cabin-triangles.json"));
    }
}
