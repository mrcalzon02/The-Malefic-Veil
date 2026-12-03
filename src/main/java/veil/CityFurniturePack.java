package veil;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/** Original CC0 room furnishings verified against the exact Beckenburg release. */
public final class CityFurniturePack {
    private static final String DIRECTORY = "beckenburg/furnishings/";
    private static final int MAX_ASSET_BYTES = 1_000_000;
    private static final Map<String, String> PINNED = Map.of(
        "level_lived_shelf_worn", "e51cce57a52da8633bb240b99d64c5f84f71913361fe510d04f6137c58da6d03",
        "level_lived_pantry_worn", "941273b6a4c428fac053bc9659d03bd15b1827239a32b1c36ae45a08439a672b",
        "level_lived_card_table_worn", "e6efc6d94cf9dd1c7bef3f20244efdff42c1be19d96d5f8d679a9abd76dd1590",
        "level_workbench_worn", "559f445c412bdc73d16412f67aaee4ef8acccd4fbc14980102935935a82bed94",
        "level_radiator_worn", "8afc8241a755210b11e0eb009c057b64dbc10fcd2803534eba98f3e9be818a63",
        "level_electrical_bank_worn", "385bd50c39a063e415a68aeb995cfccd88ee4a8f19234aeb7b9798a0316432ab",
        "level_boiler_modern_worn", "20ee5d6959c9940f9ede3206189534ef905581f262655cba85dddfed16197d7a"
    );
    private static final Map<String, GlbMesh> MESHES = new HashMap<>();

    private CityFurniturePack() {}

    public static boolean contains(String id) {
        return id != null && PINNED.containsKey(id);
    }

    public static synchronized GlbMesh model(String id) throws IOException {
        if (!contains(id)) throw new IOException("Unknown Beckenburg furnishing " + id);
        GlbMesh cached = MESHES.get(id);
        if (cached != null) return cached;
        String resource = DIRECTORY + id + ".glb";
        Path loose = Path.of("assets/game", resource);
        byte[] bytes;
        if (Files.isRegularFile(loose)) {
            try (var input = Files.newInputStream(loose)) {
                bytes = input.readNBytes(MAX_ASSET_BYTES + 1);
            }
        } else {
            try (var input = CityFurniturePack.class.getResourceAsStream("/" + resource)) {
                if (input == null) throw new IOException("Missing Beckenburg furnishing " + id);
                bytes = input.readNBytes(MAX_ASSET_BYTES + 1);
            }
        }
        if (bytes.length > MAX_ASSET_BYTES || !PINNED.get(id).equals(HostCitySceneManifest.digest(bytes)))
            throw new IOException("Beckenburg furnishing source changed: " + id);
        GlbMesh mesh = GlbMesh.read(bytes);
        var bounds = mesh.bounds();
        if (mesh.triangleCount() < 32 || mesh.surfaces().stream().noneMatch(s -> s.texture() != null)
                || !Float.isFinite(bounds[0] + bounds[1] + bounds[2] + bounds[3] + bounds[4] + bounds[5])
                || bounds[4] <= bounds[1] || bounds[1] < -.02f || bounds[4] > 2.8f)
            throw new IOException("Unusable Beckenburg furnishing " + id);
        MESHES.put(id, mesh);
        return mesh;
    }
}
