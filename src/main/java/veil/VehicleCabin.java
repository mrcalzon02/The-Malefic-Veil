package veil;

import java.util.ArrayList;
import java.util.List;

/** Fitted driver and passenger surfaces in the Kenney truck's native glTF coordinates. */
public final class VehicleCabin {
    public static final String GREEN = "vehicle-cab-green";
    public static final String GREY = "vehicle-cab-grey";
    public static final double EYE_X = -.18, EYE_HEIGHT = .700, EYE_Z = -.405;
    private static final int RUBBER=0x242423, FLOOR=0x2e3130, STEEL=0x53605d;
    private static final int INSTRUMENT=0x202827, FACE=0x323b38, DIAL=0xd1cead, NEEDLE=0xb65f3b;
    private static final int HEADLINER=0x9c9380, VENT=0x121817, FASTENER=0x7e8172;
    private static final int GLASS_BACK=0x536265;
    private static final GlbMesh GREEN_MESH=build(0x393d32,0x4d5545,0x725e49);
    private static final GlbMesh GREY_MESH=build(0x3b4548,0x545b5b,0x5c5651);

    private VehicleCabin() {}

    public static String modelId(String exteriorId) {
        return switch (exteriorId) {
            case "truck-green", "truck-green-cargo", GREEN -> GREEN;
            case "truck-grey", "truck-grey-cargo", GREY -> GREY;
            default -> throw new IllegalArgumentException("Vehicle has no fitted truck cab: " + exteriorId);
        };
    }

    public static GlbMesh mesh(String exteriorId) {
        return modelId(exteriorId).equals(GREEN) ? GREEN_MESH : GREY_MESH;
    }

    private record V(double x, double y, double z) {}

    private static GlbMesh build(int dash, int trim, int vinyl) {
        Builder mesh = new Builder();
        // Footwells and liner follow the real outer shell. These shapes stop
        // below the windshield and leave the roof belt and doors exposed.
        mesh.box(0,.303,-.477,.770,.044,.585,FLOOR);
        mesh.box(0,.525,-.205,.780,.410,.021,trim);
        mesh.box(0,.785,-.298,.782,.025,.178,HEADLINER);
        mesh.box(0,.796,-.483,.782,.023,.246,HEADLINER);
        mesh.box(0,.752,-.634,.777,.019,.066,HEADLINER);
        mesh.box(0,.833,-.456,.788,.014,.225,STEEL);
        mesh.box(-.264,.770,-.604,.203,.016,.102,trim);
        mesh.box(.258,.770,-.604,.192,.016,.102,trim);

        mesh.profile(0,.76, -.789,.483, -.625,.471, -.630,.569, -.782,.629, dash);
        mesh.box(0,.474,-.650,.747,.033,.067,trim);
        mesh.box(0,.588,-.717,.746,.020,.027,trim);
        mesh.profile(-.177,.285, -.648,.530, -.621,.540, -.620,.620, -.670,.648, INSTRUMENT);
        mesh.box(-.178,.587,-.615,.273,.085,.015,FACE);
        mesh.dial(-.213,.588,-.604,.034,-.53);
        mesh.dial(-.122,.588,-.604,.024,.65);
        for(double x:new double[]{-.264,-.081}) mesh.box(x,.556,-.604,.011,.007,.008,NEEDLE);
        mesh.box(.204,.544,-.617,.271,.071,.017,trim);
        mesh.box(.203,.575,-.602,.073,.010,.014,FASTENER);
        for(double x:new double[]{.105,.144,.183,.222,.261,.300})
            mesh.box(x,.611,-.675,.018,.006,.022,VENT);
        mesh.box(.007,.536,-.616,.069,.069,.020,INSTRUMENT);
        mesh.box(.007,.550,-.604,.045,.009,.006,DIAL);
        mesh.box(.007,.526,-.601,.041,.006,.008,FASTENER);

        for(double midpoint:new double[]{-.194,.196}) {
            mesh.box(midpoint,.376,-.429,.295,.081,.263,vinyl);
            mesh.box(midpoint,.341,-.427,.227,.029,.249,STEEL);
            mesh.profile(midpoint,.281, -.339,.414, -.288,.412, -.235,.695, -.297,.703, vinyl);
            mesh.box(midpoint,.681,-.267,.256,.035,.053,vinyl);
            mesh.box(midpoint-.085,.419,-.445,.009,.009,.218,trim);
            mesh.box(midpoint+.085,.419,-.445,.009,.009,.218,trim);
        }
        for(double side : new double[]{-1,1}) {
            mesh.box(side*.389,.439,-.482,.021,.239,.450,trim);
            mesh.box(side*.374,.494,-.469,.044,.035,.157,dash);
            mesh.box(side*.366,.528,-.492,.023,.028,.064,STEEL);
            mesh.box(side*.386,.556,-.491,.026,.014,.430,FASTENER);
            mesh.box(side*.381,.337,-.486,.026,.037,.444,STEEL);
        }
        mesh.box(0,.349,-.515,.091,.068,.274,FLOOR);
        mesh.box(.021,.430,-.521,.012,.142,.016,STEEL);
        mesh.box(.021,.507,-.521,.038,.035,.031,RUBBER);
        mesh.box(.052,.416,-.371,.026,.025,.099,RUBBER);
        for(double x:new double[]{-.271,-.189,-.127}) {
            mesh.box(x,.360,-.697,.010,.081,.015,STEEL);
            mesh.box(x,.387,-.685,.030,.037,.013,RUBBER);
        }

        double wheelX=-.192, wheelY=.572, wheelZ=-.570;
        mesh.column(wheelX,wheelY,wheelZ-.016);
        mesh.steering(wheelX,wheelY,wheelZ);
        mesh.box(.012,.752,-.713,.014,.037,.021,STEEL);
        mesh.box(.013,.733,-.709,.135,.038,.015,GLASS_BACK);
        return GlbMesh.authored(mesh.triangles);
    }

    private static final class Builder {
        private final List<GlbMesh.Triangle> triangles = new ArrayList<>();

        void triangle(V a,V b,V c,int color) {
            triangles.add(new GlbMesh.Triangle((float)a.x,(float)a.y,(float)a.z,
                (float)b.x,(float)b.y,(float)b.z,(float)c.x,(float)c.y,(float)c.z,color));
        }

        void quad(V a,V b,V c,V d,int color) {
            triangle(a,b,c,color);
            triangle(a,c,d,color);
        }

        void box(double x,double y,double z,double width,double height,double depth,int color) {
            profile(x,width,z-depth/2,y-height/2,z+depth/2,y-height/2,
                    z+depth/2,y+height/2,z-depth/2,y+height/2,color);
        }

        void profile(double x,double width,double az,double ay,double bz,double by,
                     double cz,double cy,double dz,double dy,int color) {
            double lo=x-width/2, hi=x+width/2;
            V a=new V(lo,ay,az), b=new V(lo,by,bz), c=new V(lo,cy,cz), d=new V(lo,dy,dz);
            V e=new V(hi,ay,az), f=new V(hi,by,bz), g=new V(hi,cy,cz), h=new V(hi,dy,dz);
            quad(a,b,c,d,color);
            quad(h,g,f,e,color);
            quad(a,e,f,b,color);
            quad(b,f,g,c,color);
            quad(c,g,h,d,color);
            quad(d,h,e,a,color);
        }

        void dial(double x,double y,double z,double radius,double angle) {
            V center=new V(x,y,z);
            for(int i=0;i<16;i++) {
                double a=i*Math.PI/8,b=(i+1)*Math.PI/8;
                triangle(center,new V(x+radius*Math.cos(a),y+radius*Math.sin(a),z),
                    new V(x+radius*Math.cos(b),y+radius*Math.sin(b),z),RUBBER);
            }
            for(int i=0;i<9;i++) {
                double t=-.65*Math.PI+i*.165*Math.PI;
                meshMark(x,y,z+.0015,radius*.74,radius*.92,t,.004,DIAL);
            }
            meshMark(x,y,z+.002,0,radius*.76,angle,.0045,NEEDLE);
        }

        void meshMark(double x,double y,double z,double start,double end,double a,double width,int color) {
            double c=Math.cos(a),s=Math.sin(a),dx=s*width*.5,dy=-c*width*.5;
            quad(new V(x+start*c+dx,y+start*s+dy,z),new V(x+end*c+dx,y+end*s+dy,z),
                new V(x+end*c-dx,y+end*s-dy,z),new V(x+start*c-dx,y+start*s-dy,z),color);
        }

        void column(double x,double y,double z) {
            profile(x,.047,z-.131,y+.032,z,y-.031,z,y+.018,z-.131,y+.080,STEEL);
        }

        V rim(double x,double y,double z,double angle,double radius,double depth) {
            return new V(x+Math.cos(angle)*radius,y+Math.sin(angle)*radius*.82+depth*.57,
                z-Math.sin(angle)*radius*.57+depth*.82);
        }

        void steering(double x,double y,double z) {
            double outer=.105, inner=.091, thickness=.008;
            for(int i=0;i<20;i++) {
                double a=i*Math.PI/10,b=(i+1)*Math.PI/10;
                V oa=rim(x,y,z,a,outer,thickness),ob=rim(x,y,z,b,outer,thickness);
                V ia=rim(x,y,z,a,inner,thickness),ib=rim(x,y,z,b,inner,thickness);
                V oc=rim(x,y,z,a,outer,-thickness),od=rim(x,y,z,b,outer,-thickness);
                V ic=rim(x,y,z,a,inner,-thickness),id=rim(x,y,z,b,inner,-thickness);
                quad(oa,ob,ib,ia,RUBBER);
                quad(oc,ic,id,od,RUBBER);
                quad(oa,oc,od,ob,RUBBER);
                quad(ia,ib,id,ic,RUBBER);
            }
            for(double t:new double[]{0,Math.PI,-Math.PI/2}) {
                quad(rim(x,y,z,t-.50,.024,thickness),rim(x,y,z,t-.095,inner,thickness),
                     rim(x,y,z,t+.095,inner,thickness),rim(x,y,z,t+.50,.024,thickness),STEEL);
            }
            box(x,y,z+.004,.056,.051,.022,RUBBER);
            box(x,y,z+.018,.025,.010,.007,FASTENER);
        }
    }
}
