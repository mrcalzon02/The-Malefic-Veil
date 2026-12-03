package veil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/** V3 named parcel replacement is a visual edit of two known gameplay layouts. */
public final class CityParcelFitTest {
    static final long SEED = 20261020L;
    static final String EDITOR_REVISION = "b".repeat(64);
    private static final String WRONG = "0".repeat(64);

    static WorldCreationConfig settings(String label) {
        return new WorldCreationConfig(label + " " + UUID.randomUUID().toString().substring(0,8),
            SEED, false, "multi", "normal", "normal", 2, 0, CityLayout.Version.FRONTAGE);
    }

    static HostCitySceneSelection prepare(WorldCreationConfig config, World baseline, boolean wide)
            throws IOException {
        var manifest=HostCitySceneManifest.prepare(config,baseline,CityParcelFit.SHOP,EDITOR_REVISION);
        return HostCitySceneSelection.prepare(config,baseline,manifest,
            CityParcelFit.approved(baseline,wide).orElseThrow());
    }

    public static void main(String[] args) throws Exception {
        var config=settings("Named parcel fit");
        config.saveNew();
        try {
            verify(config);
        } finally {
            clean(config.directory());
        }
        System.out.println("PASS CITY_PARCEL_FIT both named shells, exact v3, visible runtime meshes, seeded and widened gameplay anchors, fail-closed activation and rollback");
    }

    private static void verify(WorldCreationConfig config) throws Exception {
        World baseline=new World(SEED,CityLayout.Version.FRONTAGE);
        check(CityParcelFit.approved(new World(SEED,CityLayout.Version.LEGACY),false).isEmpty(),
            "Named parcel fit allowed the legacy layout");
        check(CityParcelFit.approved(new World(SEED+1,CityLayout.Version.FRONTAGE),false).isEmpty(),
            "Named parcel fit allowed a different seed");
        var selected=prepare(config,baseline,false);
        var wide=prepare(config,baseline,true);
        verifyReceipt(selected,false);
        verifyReceipt(wide,true);
        check(!wide.revision().equals(selected.revision()) &&
            !wide.resultRevision().equals(selected.resultRevision()), "Door choices share a v3 result");

        World fitted=selected.resolve(config,baseline);
        verifyFit(baseline,fitted);
        var opening=CityOpeningEdit.approved(baseline,CityParcelFit.SHOP).orElseThrow();
        World widenedOnly=new World(SEED,CityLayout.Version.FRONTAGE,opening);
        World widenedFit=wide.resolve(config,baseline);
        verifyFit(widenedOnly,widenedFit);
        check(!fitted.canWalk(41.5,119.5) && widenedFit.canWalk(41.5,119.5) &&
            !widenedFit.canWalk(39.5,119.5), "V3 lost the stock jamb or widened east lane");

        var forged=new HostCitySceneSelection(selected.manifest(),selected.edit(),WRONG);
        reject(() -> HostCitySceneSelection.read(forged.encode()).resolve(config,baseline),
            "Accepted a forged result hash");
        reject(() -> selected.resolve(settings("Neighboring saved world"),baseline),
            "Accepted a receipt from another named world");
        reject(() -> selected.manifest().validate(config,baseline,WRONG),
            "Accepted a stale editor revision");
        reject(() -> HostCitySceneSelection.read(new String(selected.encode(),StandardCharsets.US_ASCII)
                .replace("south-door=seeded","south-door=OPEN").getBytes(StandardCharsets.US_ASCII)),
            "Accepted a freeform door recipe");

        check(HostCitySceneSelection.load(config)==null,"A new world unexpectedly has selected geometry");
        selected.activate(config,baseline,null);
        var file=config.directory().resolve(HostCitySceneSelection.FILE_NAME);
        byte[] original=Files.readAllBytes(file);
        reject(() -> wide.activate(config,baseline,null),"A stale activation overwrote the current selection");
        reject(() -> forged.activate(config,baseline,selected.revision()),"An altered receipt replaced the selection");
        reject(() -> HostCitySceneSelection.clear(config,wide.revision()),"A stale clear removed the selection");
        check(Arrays.equals(original,Files.readAllBytes(file)),"Failed operations changed the active receipt bytes");

        var loaded=HostCitySceneSelection.load(config);
        check(selected.equals(loaded) && loaded.resolve(config,baseline).urbanProps.equals(fitted.urbanProps),
            "Loaded v3 did not derive the exact reviewed fit");
        wide.activate(config,baseline,selected.revision());
        check(wide.equals(HostCitySceneSelection.load(config)),"Reopening did not retain widened v3");
        HostCitySceneSelection.clear(config,wide.revision());
        check(HostCitySceneSelection.load(config)==null,"Clear left a selected parcel recipe");
    }

    private static void verifyReceipt(HostCitySceneSelection selection, boolean wide) throws IOException {
        String text=new String(selection.encode(),StandardCharsets.US_ASCII);
        check(text.startsWith("malefic-city-a-selection-v3\n")
            && text.contains("\noperation=fit-reference-kits\n")
            && text.contains("\nsouth-door="+(wide?"widened":"seeded")+"\n")
            && selection.equals(HostCitySceneSelection.read(selection.encode())),
            "The pair is not represented by a canonical v3 receipt");
    }

    private static void verifyFit(World reference, World fitted) throws IOException {
        check(fitted.sceneEdit instanceof CityParcelFit,"The resolved world lost the typed fit");
        for (int x=0;x<World.SIZE;x++) for (int z=0;z<World.SIZE;z++)
            check(reference.tile(x,z)==fitted.tile(x,z) &&
                reference.canWalk(x+.5,z+.5)==fitted.canWalk(x+.5,z+.5),"Fit changed authoritative ground geometry");
        check(reference.cityTraversal.stairs().equals(fitted.cityTraversal.stairs()),
            "The kit moved or replaced an authoritative flight");
        check(new UrbanLighting(reference).lights().equals(new UrbanLighting(fitted).lights()),
            "The fitted geometry changed published room or street light anchors");
        check(reference.pickups.size()==fitted.pickups.size(),"The fit changed pickup save slots");
        for (int i=0;i<reference.pickups.size();i++) {
            var a=reference.pickups.get(i);
            var b=fitted.pickups.get(i);
            check(a.x==b.x && a.y==b.y && a.kind==b.kind && a.elevation()==b.elevation(),
                "The fit moved or changed a pickup at slot "+i);
        }
        check(new ArenaSystems(reference,false).cargo.sites().equals(new ArenaSystems(fitted,false).cargo.sites()),
            "The freight fit changed the loading yard identity or position");

        check(outside(reference).equals(outside(fitted)),"The fit changed a third parcel or intervening street");
        var finalScene=new UrbanScene(fitted);
        for (var key:List.of(CityParcelFit.SHOP,CityParcelFit.WAREHOUSE)) {
            var before=plot(reference,key);
            var after=plot(fitted,key);
            check(reference.city.entrances(before).equals(fitted.city.entrances(after))
                && reference.cityTraversal.rooms(before).equals(fitted.cityTraversal.rooms(after)),
                "The named kit moved an entrance or changed upper-floor support");
            var source=new HashSet<>(reference.urbanProps.stream().filter(p->inPlot(p,before)).toList());
            var variants=fitted.urbanProps.stream()
                .filter(p->inPlot(p,after) && !source.contains(p)).map(World.UrbanProp::model).distinct().toList();
            boolean shop=key.equals(CityParcelFit.SHOP);
            String finish=shop?"-fitted-shop":"-fitted-warehouse";
            check(variants.stream().filter(id->id.contains(finish)).count()>=2,
                "The named parcel did not acquire its own multi-part finish family");
            check(fitted.urbanProps.stream().anyMatch(p->p.model().equals(shop?"wall-a-open":"wall-b-open")
                    && p.x()==(shop?40.5:109.5) && p.y()==(shop?109.5:28.5)
                    && p.heightOffset()==3 && !p.solid() && !source.contains(p)),
                "The reviewed covered terrace bay did not enter the scene");
            for (String id:variants) {
                var mesh=finalScene.models().get(id);
                check(mesh!=null && mesh.triangleCount()>0 && mesh.surfaces().stream().anyMatch(s->s.texture()!=null)
                    && finalScene.instances().stream().anyMatch(p->p.model().equals(id)),
                    "A fitted visual has no textured mesh or normal scene instance: "+id);
            }
        }
    }

    static CityLayout.Plot plot(World world,HostCitySceneManifest.PlotKey key) {
        return world.city.plots().stream().filter(p->p.x()==key.x() && p.y()==key.z()
             && p.template().id().equals(key.template())).findFirst().orElseThrow();
    }

    private static List<World.UrbanProp> outside(World world) {
        var shop=plot(world,CityParcelFit.SHOP);
        var warehouse=plot(world,CityParcelFit.WAREHOUSE);
        return world.urbanProps.stream().filter(p->!inPlot(p,shop)&&!inPlot(p,warehouse)).toList();
    }

    private static boolean inPlot(World.UrbanProp p,CityLayout.Plot plot) {
        int cell=CityLayout.CELL;
        return p.x()>=plot.x()*cell && p.x()<=plot.right()*cell
            && p.y()>=plot.y()*cell && p.y()<=plot.bottom()*cell;
    }

    static void check(boolean yes,String detail) {
        if (!yes) throw new AssertionError(detail);
    }

    private interface IoAction { void run() throws IOException; }
    private static void reject(IoAction action,String failure) throws IOException {
        try { action.run(); throw new AssertionError(failure); }
        catch (IOException expected) { /* This invalid receipt operation must fail closed. */ }
    }

    static void clean(Path directory) throws IOException {
        if (!Files.exists(directory)) return;
        try (var paths=Files.walk(directory)) {
            for (Path path:paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }
}
