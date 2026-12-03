package veil.gpu;

import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;
import org.beckenburg.editor.EditorProject;
import veil.CityEditorParts;
import veil.CityFurniturePack;
import veil.GGBotCarPack;
import veil.KenneyAssetPack;
import veil.UrbanLighting;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Provenance from the city index, with placement supplied only by active loaders. */
final class EditorAssetCatalog {
    static final String MODELS = "assets://models/";
    private static final String INVENTORY = "assets://inventory/";

    enum State {
        PLACEABLE("Placeable"), GAMEPLAY("In game"), STAGED("Staged"), SOURCE("Source only");

        final String label;
        State(String label) { this.label = label; }
    }

    record Entry(String id, String name, String category, String family, State state,
                 String review, String source, String license, String sha256,
                 String runtime, String keywords) {
        EditorProject.Asset asset() {
            String prefix = state == State.PLACEABLE ? MODELS : INVENTORY;
            String searchLabel = name + " · " + state.label + " · " + family;
            if (!keywords.isBlank()) searchLabel += " · " + keywords;
            return new EditorProject.Asset(prefix + id, category, searchLabel);
        }

        String details() {
            return name + "  ·  " + state.label + "\n"
                + family + "  ·  " + license + "\n"
                + "Runtime  " + runtime + "\n"
                + review + "\n"
                + "Source  " + source
                + (sha256.isEmpty() ? "" : "\nSHA-256  " + sha256);
        }
    }

    private final Map<String, Entry> entries;
    private final Set<String> placeable;
    private final List<EditorProject.Asset> palette;

    private EditorAssetCatalog(Map<String, Entry> entries) {
        this.entries = Map.copyOf(entries);
        Set<String> supported = new HashSet<>();
        for (Entry entry : entries.values()) {
            if (entry.state() == State.PLACEABLE) supported.add(entry.id());
        }
        placeable = Set.copyOf(supported);
        palette = entries.values().stream().map(Entry::asset)
            .sorted(Comparator.comparing(EditorProject.Asset::category)
                .thenComparing(EditorProject.Asset::label)
                .thenComparing(EditorProject.Asset::uri))
            .toList();
    }

    static EditorAssetCatalog load() throws IOException {
        var pack = KenneyAssetPack.load();
        Map<String, Entry> entries = readInventory(pack);
        for (String id : CityEditorParts.ids()) {
            var part = CityEditorParts.find(id);
            register(entries, new Entry(id, part.label(), "City A Kit", "City A Kit", State.PLACEABLE,
                "Seeded City A assembly mesh", "CityStructures and Kenney Retro Urban Kit 2.0",
                "Project geometry and CC0 materials", "", id + " (editor overlay and seeded city)", id));
        }
        if (GGBotCarPack.available()) {
            var cars = GGBotCarPack.required();
            for (String id : cars.names()) {
                register(entries, new Entry(id, id, "Vehicles", "GGBot", State.PLACEABLE,
                    "Pinned CC0 source archive", GGBotCarPack.ARCHIVE + " / " + cars.sourceFiles(id),
                    "CC0-1.0", GGBotCarPack.SOURCE_SHA256, id + " (scenery and editor overlay)", ""));
            }
        }
        return new EditorAssetCatalog(entries);
    }

    private static Map<String, Entry> readInventory(KenneyAssetPack pack) throws IOException {
        try (var input = EditorAssetCatalog.class.getResourceAsStream("/data/city-asset-index.json")) {
            if (input == null) throw new IOException("City model inventory missing from editor resources");
            var document = new JsonReader().parse(input);
            var rows = document.get("assets");
            if (document.getInt("schema_version") != 1 || rows == null || !rows.isArray())
                throw new IOException("Unsupported city model inventory");
            Map<String, Entry> indexed = new HashMap<>();
            for (JsonValue row : rows) {
                register(indexed, fromIndex(row, pack));
            }
            for (String model : pack.modelNames()) {
                String id = model.substring(0, model.length() - 4);
                if (!indexed.containsKey(id) || indexed.get(id).state() != State.PLACEABLE)
                    throw new IOException("Missing Kenney inventory entry " + id);
            }
            return indexed;
        } catch (RuntimeException malformed) {
            throw new IOException("Invalid city model inventory", malformed);
        }
    }

    private static void register(Map<String, Entry> entries, Entry entry) throws IOException {
        if (!entry.id().matches("[a-z0-9][a-z0-9_-]{0,119}") ||
            entries.putIfAbsent(entry.id(), entry) != null)
            throw new IOException("Invalid or duplicate city model " + entry.id());
    }

    private static Entry fromIndex(JsonValue row, KenneyAssetPack pack) throws IOException {
        String id = row.getString("id");
        String family = row.getString("source");
        String source = row.getString("source_path");
        String sha = row.getString("sha256");
        String license = row.getString("license");
        String keywords = keywords(row);
        if ("Kenney".equals(family)) {
            String model = id + ".glb";
            String actual = sha256(pack.model(model));
            String review = actual.equals(sha) ? "Original CC0 source, catalog hash matched"
                : "Local installed source differs from catalog";
            return new Entry(id, id, cityCategory(id), family, State.PLACEABLE,
                review, KenneyAssetPack.FILE + " / " + source, license, actual,
                id + " (editor overlay)", keywords);
        }

        State state = State.SOURCE;
        String review = "Source archive catalog entry";
        String runtime = "Editor placement unavailable";
        String category = family;
        if ("Beckenburg".equals(family)) {
            if (CityFurniturePack.contains(id)) {
                CityFurniturePack.model(id);
                return new Entry(id, id, "Furnishings", family, State.PLACEABLE,
                    "Original CC0 furnishing, release hash matched", source, license, sha,
                    id + " (seeded rooms and editor overlay)", keywords);
            }
            var installed = installedBeckenburg(id, sha);
            if (installed != null) {
                state = State.GAMEPLAY;
                review = "Integrated gameplay asset, source hash matched";
                runtime = installed + " (gameplay only)";
            } else if (row.has("staged_path")) {
                state = State.STAGED;
                review = "Furnishing study awaiting integration review";
            }
        } else if ("Malefic Veil".equals(family)) {
            state = State.STAGED;
            review = "Authored study awaiting promotion";
            if (id.equals("vehicle-cab-grey") || id.equals("vehicle-cab-green")) {
                state = State.GAMEPLAY;
                review = "Cab reference GLB";
                runtime = "VehicleCabin generates the live first-person interior";
            }
        }
        return new Entry(id, id, category, family, state, review, source, license, sha, runtime, keywords);
    }

    private static String cityCategory(String id) {
        if (id.startsWith("road-")) return "Roads";
        if (id.startsWith("tree-")) return "Nature";
        if (id.startsWith("truck-")) return "Vehicles";
        if (id.startsWith("detail-")) return "Details";
        return "Structures";
    }

    private static String keywords(JsonValue row) {
        Set<String> terms = new LinkedHashSet<>();
        for (String field : List.of("library", "role", "mount", "profile")) {
            String value = row.getString(field, "");
            if (!value.isBlank()) terms.add(value);
        }
        JsonValue tags = row.get("tags");
        if (tags != null) for (JsonValue tag : tags) terms.add(tag.asString());
        return String.join(" ", terms);
    }

    private static String installedBeckenburg(String id, String expectedSha) throws IOException {
        String runtime = switch (id) {
            case UrbanLighting.ROOM_FIXTURE -> UrbanLighting.ROOM_FIXTURE;
            case "level_tree_broadleaf" -> "resource-tree-broadleaf";
            case "level_tree_conifer" -> "resource-tree-conifer";
            default -> null;
        };
        if (runtime == null) return null;
        String resource = "beckenburg/" + id + ".glb";
        Path local = Path.of("assets/game", resource);
        if (Files.isRegularFile(local))
            return sha256(Files.readAllBytes(local)).equals(expectedSha) ? runtime : null;
        if (!id.equals(UrbanLighting.ROOM_FIXTURE)) return null; // GameplayMeshes requires loose trees.
        try (var input = UrbanLighting.class.getResourceAsStream("/" + resource)) {
            return input != null && sha256(input.readAllBytes()).equals(expectedSha) ? runtime : null;
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    Set<String> modelIds() { return placeable; }
    List<EditorProject.Asset> palette() { return palette; }

    Entry selected(EditorProject.Asset asset) {
        String uri = asset.uri();
        int prefix = uri.startsWith(MODELS) ? MODELS.length()
            : uri.startsWith(INVENTORY) ? INVENTORY.length() : 0;
        Entry entry = prefix == 0 ? null : entries.get(uri.substring(prefix));
        if (entry == null || !entry.asset().uri().equals(uri))
            throw new IllegalArgumentException("Unknown city model " + uri);
        return entry;
    }
}
