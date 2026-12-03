package veil;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Local visual cast from the selected Characters PSX 1.2 source models. */
public final class PsxCharacterMeshes {
    private static final String WARDEN = "psx-unraveled-warden";
    private static final String MEDIC = "psx-unraveled-medic";
    private static final String SHADE = "psx-unraveled-shade";
    private static final List<String> PENITENT = List.of(
        "psx-penitent-confessor", "psx-penitent-flagellant", "psx-penitent-votary");
    private static final String HARROWER = "psx-begotten-harrower";
    private static final String DEVOURER = "psx-begotten-devourer";
    private static final String MOURNER = "psx-begotten-mourner";
    private static final String WAILER = "psx-lost-wailer";
    private static final List<String> BEGOTTEN = List.of(HARROWER, DEVOURER, MOURNER);
    private static final List<String> IDS = List.of(WARDEN, MEDIC, SHADE, PENITENT.get(0),
        PENITENT.get(1), PENITENT.get(2), HARROWER, DEVOURER, MOURNER, WAILER);
    private static final String ENEMY_FALLBACK = "enemy-walker";
    private static final String PLAYER_PREFIX = "player-";
    private static final String CAST_DIRECTORY_PROPERTY = "veil.psx.cast";
    private static final long MAX_MODEL_BYTES = 8_000_000;

    private PsxCharacterMeshes() {}

    private static final class LocalCast {
        private static final List<Path> SOURCES = localSources();
        private static final Map<String, GlbMesh> MODELS = loadLocal(SOURCES);
        private static final Map<String, GlbMesh> PLAYER_ALIASES = playerAliases();
        private static final Map<String, ActorAnimation> MOTION = loadMotion(MODELS, SOURCES);
        private static final Map<String, GlbMesh> POSES = poseModels(MOTION);
    }

    private static List<Path> localSources() {
        String configured = System.getProperty(CAST_DIRECTORY_PROPERTY);
        if (configured != null) {
            if (configured.isBlank()) throw new IllegalArgumentException("The authored PSX cast directory is empty");
            return List.of(Path.of(configured).toAbsolutePath().normalize());
        }
        return List.of(Path.of("build", "runtime-characters"),
            Path.of(System.getProperty("user.home"), ".malefic-veil", "runtime-characters"));
    }

    private static Map<String, GlbMesh> loadLocal(List<Path> sources) {
        Path first = sources.get(0);
        var local = load(first);
        if (local.size() == IDS.size()) return local;
        if (sources.size() == 1) {
            var missing = IDS.stream().filter(id -> !local.containsKey(id)).toList();
            throw new IllegalStateException("Authored PSX cast is incomplete in " + first + ". Missing or invalid models " + missing);
        }
        var merged = new LinkedHashMap<>(load(sources.get(1)));
        merged.putAll(local);
        return Map.copyOf(merged);
    }

    private static Map<String, GlbMesh> playerAliases() {
        var aliases = new LinkedHashMap<String, GlbMesh>();
        for (String id : BEGOTTEN) {
            var mesh = models().get(id);
            if (mesh != null) aliases.put(PLAYER_PREFIX + id, mesh);
        }
        return Map.copyOf(aliases);
    }

    public static Map<String, GlbMesh> models() { return LocalCast.MODELS; }

    static void register(Map<String, GlbMesh> meshes) {
        meshes.putAll(models());
        meshes.putAll(LocalCast.PLAYER_ALIASES);
        meshes.putAll(LocalCast.POSES);
    }

    /** Resolve the host roster ID to its locally installed source without affecting gameplay identity. */
    static String playerId(PlayerAppearance appearance) {
        String selected = "psx-" + appearance.appearanceId();
        if (!models().containsKey(selected)) return appearance.meshId();
        return BEGOTTEN.contains(selected) ? PLAYER_PREFIX + selected : selected;
    }

    static String poseId(String playerModel, PlayerMotion motion) {
        if (motion == null) return playerModel;
        var animation = LocalCast.MOTION.get(playerModel);
        return animation == null ? playerModel : animation.pose(motion).modelId();
    }

    private static Map<String, ActorAnimation> loadMotion(Map<String, GlbMesh> models, List<Path> sources) {
        var animations = new LinkedHashMap<String, ActorAnimation>();
        for (var body : models.entrySet()) {
            String id = body.getKey();
            if (id.equals(WAILER)) continue;
            String playerId = BEGOTTEN.contains(id) ? PLAYER_PREFIX + id : id;
            for (Path source : sources) {
                Path candidate = source.resolve(id + "-motion.glb");
                if (!Files.isRegularFile(candidate)) continue;
                try {
                    if (Files.size(candidate) > MAX_MODEL_BYTES) throw new IOException("oversized character motion GLB");
                    var animation = ActorAnimation.precompute(playerId + "-pose", SkinGlb.read(Files.readAllBytes(candidate)));
                    checkSelectedBody(body.getValue(), animation.bindPose().mesh());
                    animations.put(playerId, animation);
                    break;
                } catch (IOException | IllegalArgumentException invalid) {
                    System.err.println("Character motion " + candidate + ": " + invalid.getMessage());
                }
            }
        }
        return Map.copyOf(animations);
    }

    private static Map<String, GlbMesh> poseModels(Map<String, ActorAnimation> animations) {
        var meshes = new LinkedHashMap<String, GlbMesh>();
        for (var animation : animations.values())
            for (var clip : PlayerMotion.Clip.values())
                for (var pose : animation.frames(clip)) meshes.put(pose.modelId(), pose.mesh());
        return Map.copyOf(meshes);
    }

    private static void checkSelectedBody(GlbMesh staticBody, GlbMesh bind) throws IOException {
        if (staticBody.triangleCount() != bind.triangleCount()
                || Math.abs(staticBody.bounds()[4] - bind.bounds()[4]) > .04f)
            throw new IOException("weighted bind pose does not match the selected body");

        // The same selected 512 px atlas may be losslessly re-encoded by Blender.
        var selectedAtlas = atlas(staticBody);
        var bindAtlas = atlas(bind);
        if (!Arrays.equals(selectedAtlas.getRGB(0, 0, 512, 512, null, 0, 512),
                bindAtlas.getRGB(0, 0, 512, 512, null, 0, 512)))
            throw new IOException("weighted bind pose does not use the selected atlas");
    }

    private static BufferedImage atlas(GlbMesh body) throws IOException {
        var ids = body.surfaces().stream().map(GlbMesh.Surface::texture).distinct().toList();
        if (ids.size() != 1 || ids.get(0) == null) throw new IOException("expected one selected atlas");
        var atlas = body.textureImage(ids.get(0));
        if (atlas == null || atlas.getWidth() != 512 || atlas.getHeight() != 512)
            throw new IOException("expected the selected 512 px atlas");
        return atlas;
    }

    static Map<String, GlbMesh> load(Path source) {
        Map<String, GlbMesh> models = new LinkedHashMap<>();
        for (String id : IDS) {
            Path file = source.resolve(id + ".glb");
            if (!Files.isRegularFile(file)) continue;
            try {
                if (Files.size(file) > MAX_MODEL_BYTES) throw new IOException("oversized character GLB");
                GlbMesh model = GlbMesh.read(Files.readAllBytes(file));
                float[] bounds = model.bounds();
                if (model.triangleCount() < 400 || model.triangleCount() > 3000 ||
                    Math.abs(bounds[1]) > .001f || bounds[4] < 1.4f || bounds[4] > 2.9f ||
                    model.surfaces().stream().anyMatch(surface -> surface.texture() == null))
                    throw new IOException("unexpected source triangles, ground pivot or UV atlas");
                models.put(id, model);
            } catch (IOException exception) {
                System.err.println("Character " + id + ": " + exception.getMessage());
            }
        }
        return Map.copyOf(models);
    }

    public static boolean isImported(String modelId) {
        return modelId != null && (models().containsKey(modelId) || LocalCast.PLAYER_ALIASES.containsKey(modelId)
            || LocalCast.POSES.containsKey(modelId));
    }

    public static boolean isEnemy(String modelId) {
        return modelId != null &&
            (ENEMY_FALLBACK.equals(modelId) || WAILER.equals(modelId) || BEGOTTEN.contains(modelId));
    }

    public static String enemyId(String kind) {
        String selected = switch (kind == null ? "" : kind) {
            case "lost-stalker" -> DEVOURER;
            case "lost-wailer" -> WAILER;
            case "lost-brute" -> MOURNER;
            default -> HARROWER;
        };
        return isImported(selected) ? selected : ENEMY_FALLBACK;
    }

    public static String factionId(String faction, int actorId, int classId) {
        int role = Math.max(0, Math.min(GameplayMeshes.HERO.length - 1, classId));
        String fallback = GameplayMeshes.HERO[role];
        String selected = switch (faction == null ? "" : faction) {
            case "THE_PENITENT" -> PENITENT.get(Math.floorMod(actorId, PENITENT.size()));
            case "THE_BEGOTTEN" -> BEGOTTEN.get(Math.floorMod(actorId, BEGOTTEN.size()));
            default -> switch (role) {
                case 0 -> WARDEN;
                case 1 -> MEDIC;
                case 2 -> SHADE;
                default -> fallback;
            };
        };
        if (isImported(selected)) return selected;
        if ("THE_PENITENT".equals(faction)) return "hero-shade";
        if ("THE_BEGOTTEN".equals(faction)) return ENEMY_FALLBACK;
        return fallback;
    }
}
