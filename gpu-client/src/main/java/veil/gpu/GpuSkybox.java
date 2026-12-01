package veil.gpu;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.Mesh;
import com.badlogic.gdx.graphics.PerspectiveCamera;
import com.badlogic.gdx.graphics.VertexAttribute;
import com.badlogic.gdx.graphics.VertexAttributes;
import com.badlogic.gdx.graphics.glutils.ShaderProgram;
import com.badlogic.gdx.math.Vector3;
import veil.WorldDayNight;

/** Two-triangle sky, projected from world directions rather than attached to the viewport. */
public final class GpuSkybox implements AutoCloseable {
    private static final String VERTEX="""
        #version 330 core
        in vec2 a_position;
        out vec2 v_screen;
        void main() {
            v_screen=a_position;
            gl_Position=vec4(a_position,0.999,1.0);
        }
        """;
    private static final String FRAGMENT="""
        #version 330 core
        in vec2 v_screen;
        uniform vec3 u_zenith;
        uniform vec3 u_horizon;
        uniform vec3 u_forward;
        uniform vec3 u_right;
        uniform vec3 u_up;
        uniform vec3 u_sun;
        uniform vec2 u_viewScale;
        uniform float u_daylight;
        out vec4 fragColor;
        float hash2(vec2 p){
            vec3 h=fract(vec3(p.xyx)*.1031);
            h+=dot(h,h.yzx+33.33);
            return fract((h.x+h.y)*h.z);
        }
        float starField(vec3 ray) {
            vec2 arc=vec2(atan(ray.z,ray.x),asin(clamp(ray.y,-1.0,1.0)));
            vec2 field=arc*vec2(122.230996,116.0);
            float width=min(.19,max(.035,length(fwidth(field))*.40));
            vec2 cell=floor(field);
            cell.x=mod(cell.x,768.0);
            float seed=hash2(cell);
            if(seed<.965) return 0.0;
            vec2 shift=vec2(hash2(cell+17.0),hash2(cell+41.0))*.46-.23;
            float radius=mix(.065,.176,hash2(cell+53.0));
            float dotShape=1.0-smoothstep(radius,radius+width,length(fract(field)-.5-shift));
            return dotShape*mix(.30,1.0,hash2(cell+94.0));
        }
        void main(){
            vec3 ray=normalize(u_forward+v_screen.x*u_viewScale.x*u_right+
                v_screen.y*u_viewScale.y*u_up);
            float height=clamp(ray.y,0.0,1.0);
            vec3 sky=mix(u_horizon,u_zenith,smoothstep(0.0,.78,height));
            float night=1.0-smoothstep(.02,.61,u_daylight);
            float horizonFade=smoothstep(.03,.23,height);
            sky+=vec3(.53,.65,.86)*starField(ray)*night*horizonFade*.72;

            float sunOffset=length(ray-u_sun);
            float sunVisibility=smoothstep(-.018,.085,u_sun.y);
            float sunCore=1.0-smoothstep(.010,.016,sunOffset);
            sky+=vec3(1.0,.84,.60)*(sunCore*.75+exp(-sunOffset*30.0)*.44)*sunVisibility;

            vec3 moon=-u_sun;
            vec3 moonRight=normalize(cross(vec3(0.0,1.0,0.0),moon));
            vec3 moonUp=cross(moon,moonRight);
            vec2 disc=vec2(dot(ray,moonRight),dot(ray,moonUp))/.023;
            float separation=length(ray-moon);
            float edge=1.0-smoothstep(.021,.023,separation);
            float phase=smoothstep(-.84,-.64,disc.x+disc.y*.22);
            float maria=(1.0-smoothstep(.18,.54,length(disc-vec2(.25,.19))))*.19;
            maria+=(1.0-smoothstep(.11,.36,length(disc-vec2(-.27,-.25))))*.13;
            float crater=(1.0-smoothstep(.08,.17,length(disc-vec2(.43,-.35))))*.14;
            float moonVisibility=smoothstep(-.012,.085,moon.y)*night;
            vec3 discColor=vec3(.82,.89,1.0)*(1.0-maria-crater);
            sky=mix(sky,discColor,edge*phase*moonVisibility);
            sky+=vec3(.22,.29,.49)*exp(-separation*49.0)*moonVisibility*.38;
            fragColor=vec4(clamp(sky,0.0,1.0),1.0);
        }
        """;
    private final Mesh quad;
    private final ShaderProgram shader;
    private final Vector3 right=new Vector3();
    private final Vector3 up=new Vector3();
    public GpuSkybox(){
        shader=new ShaderProgram(VERTEX,FRAGMENT);
        if(!shader.isCompiled())throw new IllegalStateException("PSX sky shader: "+shader.getLog());
        quad=new Mesh(true,6,0,new VertexAttribute(VertexAttributes.Usage.Position,2,"a_position"));
        quad.setVertices(new float[]{-1,-1,1,-1,1,1,-1,-1,1,1,-1,1});
    }
    public void render(WorldDayNight.Conditions time,PerspectiveCamera camera){
        Gdx.gl.glDisable(GL20.GL_DEPTH_TEST);
        Gdx.gl.glDepthMask(false);
        shader.bind();
        shader.setUniformf("u_zenith",time.skyRed(),time.skyGreen(),time.skyBlue());
        shader.setUniformf("u_horizon",time.hazeRed(),time.hazeGreen(),time.hazeBlue());
        var sun=WorldDayNight.sunDirection(time.hour());
        shader.setUniformf("u_sun",sun.x(),sun.y(),sun.z());
        shader.setUniformf("u_forward",camera.direction);
        shader.setUniformf("u_right",right.set(camera.direction).crs(camera.up).nor());
        shader.setUniformf("u_up",up.set(right).crs(camera.direction).nor());
        float vertical=(float)Math.tan(Math.toRadians(camera.fieldOfView*.5));
        shader.setUniformf("u_viewScale",vertical*camera.viewportWidth/camera.viewportHeight,vertical);
        shader.setUniformf("u_daylight",(float)time.daylight());
        quad.render(shader,GL20.GL_TRIANGLES);
        Gdx.gl.glDepthMask(true);
    }
    @Override public void close(){quad.dispose();shader.dispose();}
}
