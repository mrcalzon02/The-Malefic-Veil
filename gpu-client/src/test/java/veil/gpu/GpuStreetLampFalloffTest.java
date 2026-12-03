package veil.gpu;

import com.badlogic.gdx.ApplicationAdapter;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.Mesh;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.VertexAttribute;
import com.badlogic.gdx.graphics.VertexAttributes;
import com.badlogic.gdx.graphics.glutils.FrameBuffer;
import com.badlogic.gdx.graphics.glutils.ShaderProgram;

/** Samples a facade lit by the actual game fragment shader, without asset or camera noise. */
public final class GpuStreetLampFalloffTest {
    private static final int WIDTH = 28, HEIGHT = 360;
    private static final String WALL_VERTEX = """
        #version 330 core
        in vec2 a_position;
        out vec4 v_color;
        out float v_distance;
        out vec3 v_world;
        out vec2 v_texcoord;
        out vec3 v_normal;
        out float v_exposure;
        uniform float u_testExposure;
        void main() {
            gl_Position=vec4(a_position,0.0,1.0);
            v_color=vec4(.3,.3,.3,1.0);
            v_distance=0.0;
            v_world=vec3(a_position.x*.1,a_position.y*2.0,3.0);
            v_texcoord=vec2(.5);
            v_normal=vec3(0.0,0.0,-1.0);
            v_exposure=u_testExposure;
        }
        """;

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static int sample(int[] row, double meters) {
        return row[(int)Math.round((meters + 2) / 4 * (HEIGHT - 1))];
    }

    private static int[] pixels(ShaderProgram shader, Mesh wall, FrameBuffer frame, boolean room,
                                float exposure) {
        frame.begin();
        try {
            Gdx.gl.glDisable(GL20.GL_DEPTH_TEST);
            Gdx.gl.glClearColor(0, 0, 0, 1);
            Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT);
            shader.bind();
            shader.setUniformi("u_viewModel", 0);
            shader.setUniformi("u_roofVisibilityAudit", 0);
            shader.setUniformi("u_textured", 0);
            shader.setUniformi("u_alphaMode", 0);
            shader.setUniformi("u_lens", 0);
            shader.setUniformf("u_weatherRain", 0);
            // The vertical wall cannot accumulate snow. Mesa may remove the snow uniform.
            // A freshly linked shader already has zero snowfall if the uniform remains active.
            shader.setUniformf("u_testExposure", exposure);
            shader.setUniformf("u_ambient", .10f);
            shader.setUniformf("u_dayTint", 1, 1, 1);
            shader.setUniformf("u_haze", 0, 0, 0);
            shader.setUniformf("u_fogFar", 100);
            shader.setUniformf("u_lampStrength", .65f);
            shader.setUniformi("u_lightCount", 1);
            shader.setUniform4fv("u_pointLights[0]", new float[]{0, room ? .8f : 0, 0, 10}, 0, 4);
            shader.setUniform4fv("u_lightBounds[0]", new float[]{-1, 2, 1, 4}, 0, 4);
            shader.setUniform2fv("u_lightPower[0]", new float[]{1, room ? 0 : -1}, 0, 2);
            wall.render(shader, GL20.GL_TRIANGLE_STRIP);
            Pixmap image = Pixmap.createFromFrameBuffer(0, 0, WIDTH, HEIGHT);
            try {
                int[] result = new int[HEIGHT];
                for (int y = 0; y < HEIGHT; y++)
                    result[y] = image.getPixel(WIDTH / 2, y) >>> 24;
                return result;
            } finally {
                image.dispose();
            }
        } finally {
            frame.end();
        }
    }

    private static void check() throws ReflectiveOperationException {
        // Load the current class's string instead of inlining it into the test
        // so the same compiled test can reject the previous packaged shader.
        String fragment = (String)GpuKenneyPreview.class.getDeclaredField("FRAGMENT_SHADER").get(null);
        var shader = new ShaderProgram(WALL_VERTEX, fragment);
        var wall = new Mesh(true, 4, 0, new VertexAttribute(VertexAttributes.Usage.Position, 2, "a_position"));
        var frame = new FrameBuffer(Pixmap.Format.RGBA8888, WIDTH, HEIGHT, false);
        try {
            require(shader.isCompiled(), "City fragment shader failed to link: " + shader.getLog());
            wall.setVertices(new float[]{-1, -1, 1, -1, -1, 1, 1, 1});
            int[] street = pixels(shader, wall, frame, false, 1);
            int ambient = sample(street, 1.4);
            int pool = sample(street, -1.2);
            require(pool - ambient > 35, "Downward streetlight pool is missing");
            require(Math.abs(sample(street, .08) - ambient) <= 1,
                "Outdoor fixture lit the blank facade above its lens");
            require(sample(street, -.3) > ambient + 3 && sample(street, -.3) < pool - 15,
                "Street beam has no measurable penumbra");
            int edge = 0;
            for (int y = 1; y < HEIGHT; y++) edge = Math.max(edge, Math.abs(street[y] - street[y - 1]));
            require(edge <= 4, "Hard horizontal light band, adjacent pixel change " + edge);

            int[] sheltered = pixels(shader, wall, frame, false, 0);
            require(Math.abs(sample(sheltered, -1.2) - sample(sheltered, 1.4)) <= 1,
                "Outdoor fixture lit a sheltered surface");
            int[] room = pixels(shader, wall, frame, true, 0);
            require(sample(room, 1.4) > sample(room, -.2) + 20,
                "Room lamp lost its own above-lens illumination or leaked into lower room");
            System.out.println("PASS GPU_STREET_LAMP_FALLOFF ambient=" + ambient + " pool=" + pool
                + " penumbra=" + sample(street, -.3) + " maxAdjacent=" + edge);
        } finally {
            frame.dispose();
            wall.dispose();
            shader.dispose();
        }
    }

    public static void main(String[] args) {
        var result = new Throwable[1];
        var configuration = new Lwjgl3ApplicationConfiguration();
        configuration.setOpenGLEmulation(Lwjgl3ApplicationConfiguration.GLEmulation.GL30, 3, 3);
        configuration.setWindowedMode(WIDTH, HEIGHT);
        configuration.setInitialVisible(false);
        configuration.disableAudio(true);
        new Lwjgl3Application(new ApplicationAdapter() {
            @Override public void create() {
                try {
                    check();
                } catch (Throwable failure) {
                    result[0] = failure;
                } finally {
                    Gdx.app.exit();
                }
            }
        }, configuration);
        if (result[0] != null) throw new AssertionError("Street lamp falloff regression", result[0]);
    }
}
