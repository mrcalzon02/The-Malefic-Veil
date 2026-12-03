package veil.gpu;

import org.beckenburg.editor.EditorPalettePanel;
import org.beckenburg.editor.EditorProject.Asset;
import veil.CityEditorParts;
import veil.GGBotCarPack;
import veil.World;

import javax.swing.JList;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import java.awt.Component;
import java.awt.Container;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static veil.gpu.EditorAssetCatalog.State.GAMEPLAY;
import static veil.gpu.EditorAssetCatalog.State.PLACEABLE;
import static veil.gpu.EditorAssetCatalog.State.SOURCE;
import static veil.gpu.EditorAssetCatalog.State.STAGED;

/** Real library palette with the renderer-independent inventory from a naked game JAR. */
public final class EditorAssetCatalogTest {
    public static void main(String[] args) throws Exception {
        check(!Files.exists(Path.of("assets")), "Run the catalog gate without loose game assets");
        SwingUtilities.invokeAndWait(() -> {
            try {
                verify();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        });
    }

    private static void verify() throws IOException {
        var game = new MaleficEditorProject(new World(20261020L));
        var selected = new AtomicReference<EditorAssetCatalog.Entry>();
        var panel = new EditorPalettePanel(game, asset -> selected.set(game.sourceDetails(asset)));
        var filter = child(panel, JTextField.class);
        var list = child(panel, JList.class);
        check(filter != null && list != null, "The published palette lost its search or results control");

        int optional = GGBotCarPack.available() ? GGBotCarPack.required().names().size() : 0;
        int placeable = 124 + CityEditorParts.ids().size() + optional + 7;
        check(game.assets().size() == 294 + CityEditorParts.ids().size() + optional
                && visible(list) == game.assets().size() && game.modelIds().size() == placeable,
            "Packaged inventory and placeable counts disagree");
        var states = game.assets().stream().map(game::sourceDetails).toList();
        check(states.stream().filter(entry -> entry.state() == SOURCE).count() == 111
                && states.stream().filter(entry -> entry.state() == STAGED).count() == 49
                && states.stream().filter(entry -> entry.state() == GAMEPLAY).count() == 3,
            "Packaged source, staged or gameplay counts changed");

        filter.setText("  bEcKeNbUrG ");
        check(visible(list) == 120, "Beckenburg text search did not return the source family");
        select(list, "assets://inventory/level_light_bare_bulb_worn");
        var bulb = selected.get();
        check(bulb.state() == GAMEPLAY && bulb.runtime().contains("gameplay only")
                && bulb.sha256().equals("667f0cea625077c360859656e4a574f4e8a330f738e76153c0419ef18ded3d23")
                && bulb.details().contains("source hash matched"),
            "The embedded ceiling bulb lost its gameplay status or source proof");
        for (String id : new String[]{"level_tree_broadleaf", "level_tree_conifer"}) {
            select(list, "assets://inventory/" + id);
            check(selected.get().state() == SOURCE && selected.get().runtime().contains("unavailable"),
                "A loose-only Beckenburg tree is reported as included in the JAR");
        }
        select(list, "assets://models/level_workbench_worn");
        check(selected.get().state() == PLACEABLE && selected.get().runtime().contains("seeded rooms"),
            "The packaged source workbench should work in the game and editor: " + selected.get());

        filter.setText("City A Kit");
        check(visible(list) == 16 && CityEditorParts.ids().size() == 16, "City A Kit text search lost runtime parts");
        var window = select(list, "assets://models/city-upper-a-window");
        check(selected.get().state() == PLACEABLE && selected.get().name().contains("open frame"),
            "City A window does not expose its real mountable model");
        game.add(MaleficEditorProject.modelFromAsset(window), 1.5, 0, 0, 3, 3.21);
        var snapshot = game.snapshot();
        String revision = game.geometryRevision();
        check(snapshot.placements().size() == 1, "Positive City A kit placement did not reach the document");

        filter.setText("source only");
        check(visible(list) == 111, "Source availability is not searchable");
        var tree = select(list, "assets://inventory/level_tree_broadleaf");
        reject(() -> MaleficEditorProject.modelFromAsset(tree), "Catalog-only URI was accepted as a model");
        reject(() -> game.add(selected.get().id(), 6, 6, 0, 1, 0), "Catalog-only model was placed");
        check(game.snapshot().equals(snapshot) && game.geometryRevision().equals(revision) &&
                !Files.exists(game.documentPath()), "A rejected placement mutated or saved the scene");

        filter.setText("GGBot");
        int archiveRows = 0;
        for (int i = 0; i < visible(list); i++) {
            var asset = (Asset) list.getModel().getElementAt(i);
            if (asset.uri().startsWith("assets://models/ggbot-")) archiveRows++;
        }
        check(archiveRows == optional, "Optional archive search disagrees with the active loader");
        select(list, "assets://inventory/city-wreck-ggbot-01-car-burnt");
        check(selected.get().state() == STAGED, "A staged GGBot derivative lost its independent review status");
        if (optional > 0) {
            String vehicle = GGBotCarPack.required().names().iterator().next();
            select(list, "assets://models/" + vehicle);
            check(selected.get().state() == PLACEABLE
                    && selected.get().sha256().equals(GGBotCarPack.SOURCE_SHA256),
                "Packaged GGBot car lost its pinned source or placeable status");
        }
        System.out.printf("PASS EDITOR_ASSET_CATALOG palette=%d placeable=%d Beckenburg=120 CityAKit=16 GGBot=%d%n",
            game.assets().size(), placeable, optional);
    }

    private static int visible(JList<?> list) {
        return list.getModel().getSize();
    }

    private static Asset select(JList<?> list, String uri) {
        for (int i = 0; i < visible(list); i++) {
            var asset = (Asset) list.getModel().getElementAt(i);
            if (asset.uri().equals(uri)) {
                list.setSelectedIndex(i);
                return asset;
            }
        }
        throw new AssertionError("Search did not expose " + uri);
    }

    private static <T extends Component> T child(Container parent, Class<T> type) {
        for (var candidate : parent.getComponents()) {
            if (type.isInstance(candidate)) return type.cast(candidate);
            if (candidate instanceof Container nested) {
                var found = child(nested, type);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void reject(Runnable action, String failure) {
        try {
            action.run();
            throw new AssertionError(failure);
        } catch (IllegalArgumentException expected) {
            // Invalid inventory rows must fail before committing the snapshot.
        }
    }

    private static void check(boolean valid, String failure) {
        if (!valid) throw new AssertionError(failure);
    }
}
