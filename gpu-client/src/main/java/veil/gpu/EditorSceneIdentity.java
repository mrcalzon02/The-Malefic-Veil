package veil.gpu;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;
import veil.CityLayout;
import veil.WorldCreationConfig;

/** Geometry ownership is independent of the water SDK's seed document. */
record EditorSceneIdentity(UUID worldId, long seed, CityLayout.Version layout, boolean named) {
    EditorSceneIdentity {
        Objects.requireNonNull(worldId);
        Objects.requireNonNull(layout);
    }

    static EditorSceneIdentity named(WorldCreationConfig world) {
        return new EditorSceneIdentity(world.worldId(), world.seed(), world.cityLayout(), true);
    }

    static EditorSceneIdentity seedOnly(long seed, CityLayout.Version layout) {
        byte[] key = ("malefic-editor-seed:" + seed + ":" + layout.id()).getBytes(StandardCharsets.UTF_8);
        return new EditorSceneIdentity(UUID.nameUUIDFromBytes(key), seed, layout, false);
    }

    Path geometryPath(Path root) {
        Path family = named ? root.resolve("world-" + worldId) : root;
        return family.resolve("seed-" + seed).resolve("layout-" + layout.id()).resolve("city-A.properties");
    }

    Path legacyPath(Path root) {
        return root.resolve("seed-" + seed).resolve("city-A.properties");
    }
}
