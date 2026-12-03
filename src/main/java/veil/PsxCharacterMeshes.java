package veil;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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

    private PsxCharacterMeshes() {}

    private static final class LocalCast {
        private static final Map<String, GlbMesh> MODELS = loadLocal();
        private static final Map<String, GlbMesh> PLAYER_ALIASES = playerAliases();
    }

    private static Map<String, GlbMesh> loadLocal() {
        var local = load(Path.of("build", "runtime-characters"));
        if (local.size() == IDS.size()) return local;
        var profile = new LinkedHashMap<>(load(Path.of(System.getProperty("user.home"), ".malefic-veil", "runtime-characters")));
        profile.putAll(local);
        return Map.copyOf(profile);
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
    }

    /** Resolve the host roster ID to its locally installed source without affecting gameplay identity. */
    static String playerId(PlayerAppearance appearance) {
        String selected = "psx-" + appearance.appearanceId();
        if (!models().containsKey(selected)) return appearance.meshId();
        return BEGOTTEN.contains(selected) ? PLAYER_PREFIX + selected : selected;
    }

    static Map<String, GlbMesh> load(Path source) {
        Map<String, GlbMesh> models = new LinkedHashMap<>();
        for (String id : IDS) {
            Path file = source.resolve(id + ".glb");
            if (!Files.isRegularFile(file)) continue;
            try {
                if (Files.size(file) > 8_000_000) throw new IOException("oversized character GLB");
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
        return modelId != null && (models().containsKey(modelId) || LocalCast.PLAYER_ALIASES.containsKey(modelId));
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
