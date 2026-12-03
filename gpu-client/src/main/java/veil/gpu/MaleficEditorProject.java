package veil.gpu;

import org.beckenburg.editor.EditorProject;
import dev.mrcalzon.water.WaterDocument;
import dev.mrcalzon.water.WaterEditorModel;
import dev.mrcalzon.water.WaterPlacement;
import veil.CityEditorParts;
import veil.CityEditorPilot;
import veil.CityFacadeEdit;
import veil.CityOpeningEdit;
import veil.CitySceneEdit;
import veil.GGBotCarPack;
import veil.HostCitySceneManifest;
import veil.HostCitySceneSelection;
import veil.KenneyAssetPack;
import veil.UrbanScene;
import veil.World;
import veil.WorldCreationConfig;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Malefic Veil adapter for the ACTUAL independently published LevelEditorKit.
 * Engine-independent history, palette, asset URI policy and tools are NOT copied.
 * This game's format stores a render-only authoring layer separate from generated
 * city assets and the multiplayer host's immutable collision/structure rules.
 */
public final class MaleficEditorProject implements EditorProject<MaleficEditorProject.Snapshot> {
    public record Placement(String id,String model,double x,double z,
                            double yaw,double scale,double elevation) {
        public UrbanScene.ModelInstance instance(){
            return new UrbanScene.ModelInstance(model,x,z,yaw,scale,1,elevation);
        }
    }
    public record Snapshot(List<Placement> placements,int nextId) {
        public Snapshot{placements=List.copyOf(placements);}
    }
    private final long seed;
    private final World generatedWorld;
    private final WorldCreationConfig worldSettings;
    private final EditorSceneIdentity identity;
    private final EditorGeometryFile geometry;
    private String persistedGeometryRevision;
    private final Path waterFile;
    private final Set<String> allowed;
    private WaterEditorModel waterEditor;
    private Runnable detachWaterListener=()->{};
    private String persistedWaterRevision;
    private final AtomicReference<WaterDocument> publishedWater=new AtomicReference<>();
    private volatile List<Placement> published=List.of();
    private int nextId=1;

    public MaleficEditorProject(World world)throws IOException{
        this(world,null);
    }
    public MaleficEditorProject(World world,WorldCreationConfig settings)throws IOException{
        this.generatedWorld=Objects.requireNonNull(world);
        this.worldSettings=settings;
        this.seed=world.seed;
        if(settings!=null&&(settings.seed()!=seed||settings.cityLayout()!=world.city.version()))
            throw new IOException("Editor world identity differs from the active city");
        identity=settings==null?EditorSceneIdentity.seedOnly(seed,world.city.version()):
            EditorSceneIdentity.named(settings);
        Path root=Path.of(System.getProperty("veil.editor.dir","worlds/editor"));
        // The water SDK and host import paths remain separate from geometry.
        waterFile=identity.legacyPath(root).resolveSibling("city-A.water").toAbsolutePath().normalize();
        Set<String> models=new TreeSet<>();
        for(String name:KenneyAssetPack.load().modelNames())
            if(name.endsWith(".glb"))models.add(name.substring(0,name.length()-4));
        if(GGBotCarPack.available())models.addAll(GGBotCarPack.required().names());
        models.addAll(CityEditorParts.ids());
        allowed=Set.copyOf(models);
        if(allowed.isEmpty())throw new IOException("No licensed editor source models");
        geometry=new EditorGeometryFile(root,identity,allowed);
        load();
        reloadWater();
    }
    private void publish(List<Placement> next,int nextId){
        Snapshot candidate=new Snapshot(next,nextId);
        geometry.validate(candidate);
        published=candidate.placements();
        this.nextId=candidate.nextId();
    }
    public List<Placement> placements(){return published;}
    public Set<String> modelIds(){return allowed;}
    public String id(){return "malefic-veil/city-A/"+identity.worldId()+"/layout-"+identity.layout().id();}
    public String title(){return "The Malefic Veil — City Authoring";}
    public Path documentPath(){return geometry.path();}
    public Path legacyGeometryPath(){return geometry.legacyPath();}
    public synchronized boolean canImportLegacyGeometry(){
        return persistedGeometryRevision==null&&published.isEmpty()&&geometry.legacyExists()
            &&!Files.exists(geometry.path(),LinkOption.NOFOLLOW_LINKS);
    }
    public synchronized String geometryRevision(){return geometry.revision(snapshot());}
    public Path waterDocumentPath(){return waterFile;}
    /** Immutable document publication separates Swing edits from the GL thread. */
    public WaterDocument waterDocument(){return publishedWater.get();}
    public WaterEditorModel water(){return waterEditor;}
    /**
     * Native editor action: move one existing selected authored water body to
     * the live camera target without changing its ID, level, shape or height.
     * The independent SDK owns validation, revision, history and publication.
     */
    public synchronized void moveSelectedWaterTo(double worldX,double worldZ){
        if(!Double.isFinite(worldX)||!Double.isFinite(worldZ)||
           Math.abs(worldX)>8192||Math.abs(worldZ)>8192)
            throw new IllegalArgumentException("Invalid water target location");
        List<WaterPlacement> selected=waterEditor.selected();
        if(selected.size()!=1)
            throw new IllegalStateException("Select exactly one water surface");
        WaterPlacement anchor=selected.get(0);
        waterEditor.transformSelected(p->p.moved(
            worldX-anchor.x(),0,worldZ-anchor.z()));
    }
    /** Duplicate one authored surface at the live camera target, retaining
     * material and shape, with an independent ID and SDK-owned undo history. */
    public synchronized String duplicateSelectedWaterTo(double worldX,double worldZ){
        if(!Double.isFinite(worldX)||!Double.isFinite(worldZ)||
           Math.abs(worldX)>8192||Math.abs(worldZ)>8192)
            throw new IllegalArgumentException("Invalid water copy target");
        List<WaterPlacement> selected=waterEditor.selected();
        if(selected.size()!=1)
            throw new IllegalStateException("Select exactly one water surface to copy");
        WaterPlacement source=selected.get(0);
        waterEditor.duplicateSelected(worldX-source.x(),worldZ-source.z());
        List<WaterPlacement> copies=waterEditor.selected();
        if(copies.size()!=1||copies.get(0).id().equals(source.id()))
            throw new IllegalStateException("Water SDK did not select a new copy");
        return copies.get(0).id();
    }
    /** Use the imported water SDK history; listeners publish each restored document to GL. */
    public synchronized void undoWaterEdit(){
        if(!waterEditor.undo())throw new IllegalStateException("No water edit to undo");
    }
    public synchronized void redoWaterEdit(){
        if(!waterEditor.redo())throw new IllegalStateException("No water edit to redo");
    }
    public synchronized void reloadWater() throws IOException {
        WaterDocument loaded;
        boolean exists=Files.exists(waterFile);
        if(exists){
            try(InputStream input=Files.newInputStream(waterFile)){
                loaded=WaterDocument.read(input);
            }
        }else loaded=new WaterDocument("seed-"+seed,List.of());
        if(!loaded.level().equals("seed-"+seed))
            throw new IOException("Water document belongs to another world seed");
        WaterEditorModel restored=new WaterEditorModel(loaded);
        // A detached inspector must not republish stale edits after reload.
        detachWaterListener.run();
        detachWaterListener=restored.listen(()->publishedWater.set(restored.document()));
        waterEditor=restored;
        publishedWater.set(loaded);
        persistedWaterRevision=exists?loaded.revision():null;
    }
    public synchronized void saveWater() throws IOException {
        saveWater(waterDocument().revision());
    }
    /** Reject stale UI requests and another editor's on-disk revision instead
     * of silently clobbering a previously saved water polygon. The SDK file
     * remains authoritative; this guard belongs to the Veil editor adapter. */
    public synchronized void saveWater(String expectedRevision) throws IOException {
        WaterDocument current=waterDocument();
        if(expectedRevision==null||!expectedRevision.equals(current.revision()))
            throw new IOException("Stale water editor revision; retry from current view");
        String onDisk=null;
        if(Files.exists(waterFile)){
            try(InputStream input=Files.newInputStream(waterFile)){
                WaterDocument saved=WaterDocument.read(input);
                if(!saved.level().equals("seed-"+seed))
                    throw new IOException("Water document belongs to another world seed");
                onDisk=saved.revision();
            }
        }
        if(!Objects.equals(onDisk,persistedWaterRevision))
            throw new IOException("Water document changed on disk; reload before saving");
        current.save(waterFile);
        persistedWaterRevision=current.revision();
        if(current.equals(waterEditor.document()))waterEditor.markSaved();
    }
    public List<Node> hierarchy(){
        List<Node> nodes=new ArrayList<>();
        nodes.add(new Node("generated-city-A","GENERATED","City A generated base (protected)",66,0,66));
        for(Placement item:published){
            var part=CityEditorParts.find(item.model());
            nodes.add(new Node(item.id(),part==null?"PROP":part.role().name(),
                item.id()+"  "+(part==null?item.model():part.label()),item.x(),item.elevation(),item.z()));
        }
        return List.copyOf(nodes);
    }
    public List<Asset> assets(){
        List<Asset> assets=new ArrayList<>();
        for(String id:allowed){
            var part=CityEditorParts.find(id);
            String category=part!=null?"City A Kit":id.startsWith("road-")?"Roads":
                id.startsWith("tree-")?"Nature":
                id.startsWith("truck-")||id.startsWith("ggbot-")?"Vehicles":
                id.startsWith("detail-")?"Details":"Structures";
            assets.add(new Asset("assets://models/"+id,category,part==null?id:part.label()));
        }
        assets.sort(Comparator.comparing(Asset::category).thenComparing(Asset::label));
        return List.copyOf(assets);
    }
    public synchronized Snapshot snapshot(){return new Snapshot(published,nextId);}
    public synchronized void restore(Snapshot copy){
        Objects.requireNonNull(copy);
        publish(copy.placements(),copy.nextId());
    }
    public static String modelFromAsset(Asset asset){
        String prefix="assets://models/";
        if(!asset.uri().startsWith(prefix))
            throw new IllegalArgumentException("Not a source mesh: "+asset.uri());
        return asset.uri().substring(prefix.length());
    }
    public synchronized Placement add(String model,double x,double z,
                                      double yaw,double scale,double elevation){
        if(nextId>=EditorGeometryFile.ID_LIMIT)throw new IllegalStateException("Editor ID limit");
        Placement item=new Placement("edit-"+nextId,model,x,z,yaw,scale,elevation);
        List<Placement> updated=new ArrayList<>(published);
        updated.add(item);publish(updated,nextId+1);
        return item;
    }
    public synchronized int addPilot(CityEditorPilot.Kind kind,double x,double z){
        var parts=CityEditorPilot.build(kind).placementsAt(x,z,0);
        if(nextId>EditorGeometryFile.ID_LIMIT-parts.size())
            throw new IllegalStateException("Editor ID limit");
        List<Placement> updated=new ArrayList<>(published);
        int id=nextId;
        for(var part:parts)
            updated.add(new Placement("edit-"+id++,part.model(),part.x(),part.z(),
                part.yaw(),part.scale(),part.elevation()));
        publish(updated,id);
        return parts.size();
    }
    public synchronized Placement get(String id){
        for(Placement item:published)if(item.id().equals(id))return item;
        throw new IllegalArgumentException("No such authored object: "+id);
    }
    public synchronized void transform(String id,double x,double z,
                                       double yaw,double scale,double elevation){
        List<Placement> updated=new ArrayList<>(published);
        int idx=-1;
        for(int i=0;i<updated.size();i++)
            if(updated.get(i).id().equals(id)){idx=i;break;}
        if(idx<0)throw new IllegalArgumentException("Cannot transform generated object "+id);
        Placement item=updated.get(idx);
        updated.set(idx,new Placement(id,item.model(),x,z,yaw,scale,elevation));
        publish(updated,nextId);
    }
    public synchronized void delete(String id){
        List<Placement> updated=new ArrayList<>(published);
        if(!updated.removeIf(item->item.id().equals(id)))
            throw new IllegalArgumentException("Cannot delete a generated object");
        publish(updated,nextId);
    }
    public synchronized void load() throws IOException {
        EditorGeometryFile.Document document=geometry.read();
        if(document==null){
            publish(List.of(),1);
            persistedGeometryRevision=null;
        }else{
            publish(document.snapshot().placements(),document.snapshot().nextId());
            persistedGeometryRevision=document.revision();
        }
    }

    @Override public synchronized void save() throws IOException {
        saveGeometry(geometryRevision());
    }

    /** A delayed UI action cannot save a different working revision. */
    public synchronized void saveGeometry(String expectedRevision) throws IOException {
        Snapshot working=snapshot();
        if(!geometry.revision(working).equals(expectedRevision))
            throw new IOException("Stale geometry revision. Review the current editor state before saving.");
        persistedGeometryRevision=geometry.write(working,persistedGeometryRevision);
    }

    public List<HostCitySceneManifest.PlotKey> reviewablePlots(){
        return worldSettings==null?List.of():HostCitySceneManifest.reviewablePlots(generatedWorld);
    }

    private EditorGeometryFile.Document savedGeometryForReview()throws IOException{
        if(worldSettings==null)throw new IOException("Open a named saved world to export a plot review.");
        EditorGeometryFile.Document saved=geometry.read();
        if(saved==null||!saved.revision().equals(persistedGeometryRevision)||
           !saved.revision().equals(geometryRevision()))
            throw new IOException("Save the current geometry, or reload if it changed on disk.");
        return saved;
    }

    public synchronized HostCitySceneManifest preparePlotReview(HostCitySceneManifest.PlotKey plot)throws IOException{
        var saved=savedGeometryForReview();
        return HostCitySceneManifest.prepare(worldSettings,generatedWorld,plot,saved.revision());
    }

    public synchronized void exportPlotReview(Path file,HostCitySceneManifest review)throws IOException{
        var saved=savedGeometryForReview();
        review.validate(worldSettings,generatedWorld,saved.revision());
        CitySceneReviewBundle.write(file,review,geometry.reviewBytes(saved.revision()));
    }

    public List<CityFacadeEdit> facadeBays(HostCitySceneManifest.PlotKey plot) {
        return worldSettings == null ? List.of() : CityFacadeEdit.allowedBays(generatedWorld, plot);
    }

    public Optional<CityOpeningEdit> southDoorway(HostCitySceneManifest.PlotKey plot) {
        return worldSettings == null ? Optional.empty() : CityOpeningEdit.approved(generatedWorld, plot);
    }

    public synchronized HostCitySceneSelection prepareFacadeReview(CityFacadeEdit edit) throws IOException {
        return prepareCityEditReview(edit);
    }

    public synchronized HostCitySceneSelection prepareOpeningReview(CityOpeningEdit edit) throws IOException {
        return prepareCityEditReview(edit);
    }

    private HostCitySceneSelection prepareCityEditReview(CitySceneEdit edit) throws IOException {
        if (edit == null) throw new IOException("Choose an eligible City A edit");
        var saved = savedGeometryForReview();
        var manifest = HostCitySceneManifest.prepare(worldSettings, generatedWorld, edit.plot(), saved.revision());
        return HostCitySceneSelection.prepare(worldSettings, generatedWorld, manifest, edit);
    }

    private void validateFacadeReview(HostCitySceneSelection expected, String savedRevision) throws IOException {
        if (expected == null) throw new IOException("Choose a City A edit review");
        if (!expected.manifest().editorRevision().equals(savedRevision))
            throw new IOException("This City A review is for a different saved geometry revision");
        expected.validate(worldSettings, generatedWorld);
    }

    public synchronized void exportFacadeReview(Path file, HostCitySceneSelection expected) throws IOException {
        var saved = savedGeometryForReview();
        validateFacadeReview(expected, saved.revision());
        CitySceneReviewBundle.writeFacade(file, expected, geometry.reviewBytes(saved.revision()));
    }

    public synchronized HostCitySceneSelection readFacadeReview(Path file) throws IOException {
        var saved = savedGeometryForReview();
        return readFacadeReview(file, saved.revision(), geometry.reviewBytes(saved.revision()));
    }

    private HostCitySceneSelection readFacadeReview(Path file, String revision, byte[] exactGeometry)
            throws IOException {
        var bundle = CitySceneReviewBundle.read(file);
        if (bundle.selection() == null)
            throw new IOException("This review has no City A edit. Export a facade or doorway review first.");
        if (!Arrays.equals(exactGeometry, bundle.geometryDocument()))
            throw new IOException("Saved editor geometry differs from this City A review");
        validateFacadeReview(bundle.selection(), revision);
        return bundle.selection();
    }

    public HostCitySceneSelection activeFacadeSelection() throws IOException {
        if (worldSettings == null) throw new IOException("Open a named saved world to select a City A review.");
        return HostCitySceneSelection.load(worldSettings);
    }

    public Path facadeSelectionPath() throws IOException {
        if (worldSettings == null) throw new IOException("Open a named saved world to select a City A review.");
        return worldSettings.directory().resolve(HostCitySceneSelection.FILE_NAME);
    }

    /** Repeat the review checks at commit time in case the file or scene changed during confirmation. */
    public synchronized void activateFacadeReview(Path file, String confirmedReviewRevision,
                                                  String expectedActiveRevision) throws IOException {
        var saved = savedGeometryForReview();
        geometry.useSavedReview(saved.revision(), exactGeometry -> {
            var review = readFacadeReview(file, saved.revision(), exactGeometry);
            if (!review.revision().equals(confirmedReviewRevision))
                throw new IOException("City A review changed after confirmation. Reopen it before selecting.");
            review.activate(worldSettings, generatedWorld, expectedActiveRevision);
        });
    }

    public synchronized void clearFacadeSelection(String expectedActiveRevision) throws IOException {
        if (worldSettings == null) throw new IOException("Open a named saved world to restore its seeded City A layout.");
        HostCitySceneSelection.clear(worldSettings, expectedActiveRevision);
    }

    /** Import a copied, seed-only v1 snapshot into an unused target after explicit user action. */
    public synchronized int importLegacyGeometry() throws IOException {
        if(!canImportLegacyGeometry())
            throw new IOException("Legacy import requires an existing source and an unused geometry document");
        Snapshot incoming=geometry.readLegacy();
        if(incoming.placements().isEmpty())
            throw new IOException("The legacy geometry document has no placements to import");
        String revision=geometry.write(incoming,null);
        publish(incoming.placements(),incoming.nextId());
        persistedGeometryRevision=revision;
        return incoming.placements().size();
    }
}
