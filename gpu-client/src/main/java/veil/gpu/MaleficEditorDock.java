package veil.gpu;

import org.beckenburg.editor.EditorHistory;
import org.beckenburg.editor.EditorPalettePanel;
import org.beckenburg.editor.EditorProject;
import dev.mrcalzon.water.WaterEditorPanel;
import veil.CityEditorParts;
import veil.CityEditorPilot;
import veil.CityFacadeEdit;
import veil.CityOpeningEdit;
import veil.CityParcelFit;
import veil.CitySceneEdit;
import veil.HostCitySceneManifest;
import veil.HostCitySceneSelection;
import veil.HostWorldWater;
import veil.WorldCreationConfig;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.swing.*;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.*;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Thin project-specific Swing dock. The palette and transactional editing
 * history come from the separately published LevelEditorKit-Java17.jar.
 * The live libGDX viewport is NOT duplicated in Swing.
 */
public final class MaleficEditorDock implements AutoCloseable {
    public record View(double x,double z,double yaw,double waterY){}
    private final MaleficEditorProject project;
    private final Supplier<View> view;
    private EditorHistory<MaleficEditorProject.Snapshot> history;
    private volatile String selectedId;
    private EditorAssetCatalog.Entry sourceAsset;
    private JButton placeButton;
    private JFrame frame;
    private WaterEditorPanel waterPanel;
    private JList<EditorProject.Node> objects;
    private DefaultListModel<EditorProject.Node> rows;
    private final JSpinner x=new JSpinner(new SpinnerNumberModel(66.0,-8192.0,8192.0,.25));
    private final JSpinner z=new JSpinner(new SpinnerNumberModel(66.0,-8192.0,8192.0,.25));
    private final JSpinner height=new JSpinner(new SpinnerNumberModel(0.0,-512.0,512.0,.25));
    private final JSpinner yaw=new JSpinner(new SpinnerNumberModel(0.0,-100000.0,100000.0,.1));
    private final JSpinner scale=new JSpinner(new SpinnerNumberModel(1.0,.05,12.0,.1));
    private JLabel status;
    private PsxHorrorSwingSkin skin;
    public MaleficEditorDock(MaleficEditorProject project,Supplier<View> view){
        this.project=project;this.view=view;
        history=new EditorHistory<>(project,80);
    }
    public void open(){SwingUtilities.invokeLater(this::show);}
    private JPanel fields(){
        JPanel panel=new JPanel(new GridLayout(2,5,3,2));
        for(String name:List.of("X","Z","Height","Yaw (rad)","Scale"))
            panel.add(new JLabel(name));
        for(JSpinner spinner:List.of(x,z,height,yaw,scale))
            panel.add(spinner);
        return panel;
    }
    private double val(JSpinner s){return ((Number)s.getValue()).doubleValue();}
    private void operation(String description,Runnable action){
        try{
            action.run();
            refresh();
            status.setText(description+" ✓  (not saved)");
        }catch(RuntimeException failure){
            JOptionPane.showMessageDialog(frame,failure.getMessage(),"Editor",
                JOptionPane.ERROR_MESSAGE);
        }
    }
    private void modify(){
        String selected=selectedId;
        if(selected==null||selected.equals("generated-city-A")){
            status.setText("Select an authored object, not protected world geometry");return;
        }
        operation("Transform",()->history.execute(()->project.transform(selected,
            val(x),val(z),val(yaw),val(scale),val(height))));
    }
    private void place(){
        if(sourceAsset==null||sourceAsset.state()!=EditorAssetCatalog.State.PLACEABLE){
            status.setText("Select a Placeable model");return;
        }
        View camera=view.get();
        double targetX=camera.x()+Math.cos(camera.yaw())*5;
        double targetZ=camera.z()+Math.sin(camera.yaw())*5;
        String model=sourceAsset.id();
        var part=CityEditorParts.find(model);
        var pose=part==null?new CityEditorParts.Pose(targetX,targetZ,0,1,0):
            CityEditorParts.snap(part,targetX,targetZ,camera.yaw()-Math.PI/2,val(height));
        operation(part==null?"Placed":"Snapped "+part.label(),()->history.execute(()->{
            selectedId=project.add(model,pose.x(),pose.z(),pose.yaw(),pose.scale(),pose.elevation()).id();
        }));
    }
    private void addPilot(CityEditorPilot.Kind kind,String name){
        View camera=view.get();
        double bay=veil.CityLayout.SECTION;
        double x=Math.rint((camera.x()+Math.cos(camera.yaw())*7)/bay)*bay;
        double z=Math.rint((camera.z()+Math.sin(camera.yaw())*7)/bay)*bay;
        operation("Placed "+name,()->history.execute(()->project.addPilot(kind,x,z)));
    }
    private void delete(){
        String id=selectedId;
        if(id==null||id.equals("generated-city-A")){status.setText("Select an authored object");return;}
        operation("Deleted",()->{history.execute(()->project.delete(id));selectedId=null;});
    }
    private void importLegacyGeometry(){
        String prompt="Copy geometry from "+project.legacyGeometryPath()
            +" into the selected world? The v1 file records only the seed. Confirm the layout matches. "
            +"The original file and water are kept.";
        if(JOptionPane.showConfirmDialog(frame,prompt,"Import legacy geometry",
                JOptionPane.OK_CANCEL_OPTION,JOptionPane.QUESTION_MESSAGE)!=JOptionPane.OK_OPTION)return;
        try{
            int imported=project.importLegacyGeometry();
            history=new EditorHistory<>(project,80);
            refresh();
            status.setText("Imported "+imported+" legacy placements");
        }catch(IOException failure){
            JOptionPane.showMessageDialog(frame,failure.getMessage(),"Legacy import refused",JOptionPane.ERROR_MESSAGE);
        }
    }
    private void save(){
        try{project.saveGeometry(project.geometryRevision());
            refresh();status.setText("Saved scene geometry");}
        catch(IOException failure){JOptionPane.showMessageDialog(frame,failure.getMessage(),
            "Cannot save editor document",JOptionPane.ERROR_MESSAGE);}
    }
    private record SavedWorld(WorldCreationConfig config){
        public String toString(){return config.worldName()+" (seed "+config.seed()+")";}
    }
    /** Deliberate, revision-confirmed export. Never infer a host save from an editor path. */
    private void exportWaterToHost(){
        try{
            if(project.water().dirty()||!Files.isRegularFile(project.waterDocumentPath()))
                throw new IOException("Save authored water in the editor before exporting");
            List<SavedWorld> worlds=WorldCreationConfig.list().stream()
                .filter(w->("seed-"+w.seed()).equals(project.waterDocument().level()))
                .map(SavedWorld::new).toList();
            if(worlds.isEmpty())throw new IOException(
                "No existing saved host world matches this editor seed");
            Object choice=JOptionPane.showInputDialog(frame,
                "Choose an existing saved world with the SAME seed:",
                "Export authored water to dedicated host",JOptionPane.QUESTION_MESSAGE,
                null,worlds.toArray(),worlds.get(0));
            if(choice==null)return;
            WorldCreationConfig selected=((SavedWorld)choice).config();
            Path destination=selected.directory().resolve("city-A.water");
            String editorRevision=project.waterDocument().revision();
            String hostRevision=new HostWorldWater(selected.directory(),selected.seed())
                .snapshot().revision();
            String prompt="Source: "+project.waterDocumentPath()+"\nDestination: "+destination+
                "\nEditor revision: "+editorRevision.substring(0,12)+
                "\nHost revision: "+hostRevision.substring(0,12)+
                "\nOverwrite selected host water? A running host must reload explicitly.";
            if(JOptionPane.showConfirmDialog(frame,prompt,
                    "Confirm host water import",JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE)!=JOptionPane.YES_OPTION)return;
            HostWorldWater.Snapshot imported=HostWorldWater.importSavedEditorWater(
                project.waterDocumentPath(),selected,editorRevision,hostRevision);
            status.setText("Exported "+imported.module().bodies().size()+
                " water surfaces to "+selected.worldName()+" (host reload required)");
        }catch(IOException|RuntimeException failure){
            JOptionPane.showMessageDialog(frame,failure.getMessage(),
                "Host water export refused",JOptionPane.ERROR_MESSAGE);
        }
    }
    private record ReviewPlot(HostCitySceneManifest.PlotKey key){
        @Override public String toString(){
            return key.template()+" (parcel "+key.x()+", "+key.z()+")";
        }
    }

    private void exportPlotReview(){
        try{
            var plots=project.reviewablePlots().stream().map(ReviewPlot::new).toArray(ReviewPlot[]::new);
            if(plots.length==0)
                throw new IOException("Open a saved world with a reviewable City A shop or warehouse.");
            Object choice=JOptionPane.showInputDialog(frame,"Choose a seeded plot to review",
                "City A plot review",JOptionPane.QUESTION_MESSAGE,null,plots,plots[0]);
            if(choice==null)return;
            var review=project.preparePlotReview(((ReviewPlot)choice).key());
            JFileChooser chooser=new JFileChooser(project.documentPath().getParent().toFile());
            chooser.setDialogTitle("Export the saved editor scene and seeded plot review");
            String name="city-A-"+review.plot().x()+"-"+review.plot().z()+"-"+
                review.revision().substring(0,12)+".city-review.zip";
            chooser.setSelectedFile(project.documentPath().resolveSibling(name).toFile());
            if(chooser.showSaveDialog(frame)!=JFileChooser.APPROVE_OPTION)return;
            Path output=chooser.getSelectedFile().toPath();
            project.exportPlotReview(output,review);
            status.setText("Exported review "+output.getFileName());
        }catch(IOException|RuntimeException failure){
            JOptionPane.showMessageDialog(frame,failure.getMessage(),"Cannot export plot review",
                JOptionPane.ERROR_MESSAGE);
        }
    }

    private record ReviewChoice(CitySceneEdit edit) {
        @Override public String toString() {
            if (edit instanceof CityOpeningEdit) return "Open south doorway";
            CityFacadeEdit facade = (CityFacadeEdit) edit;
            String side = facade.side().name().toLowerCase(Locale.ROOT);
            return "Storey " + (facade.level() + 1) + ", " + side + " side, bay " + (facade.bay() + 1)
                + "  ·  " + facade.expectedModel() + " → " + facade.replacementModel();
        }
    }

    private JFileChooser facadeChooser(String title) {
        var chooser = new JFileChooser(project.documentPath().getParent().toFile());
        chooser.setDialogTitle(title);
        chooser.setFileFilter(new FileNameExtensionFilter("City A review ZIP", "zip"));
        return chooser;
    }

    private List<ReviewChoice> reviewChoices(HostCitySceneManifest.PlotKey plot) {
        var choices = new ArrayList<ReviewChoice>();
        project.facadeBays(plot).forEach(bay -> choices.add(new ReviewChoice(bay)));
        project.southDoorway(plot).ifPresent(opening -> choices.add(new ReviewChoice(opening)));
        return List.copyOf(choices);
    }

    private void exportFacadeReview() {
        try {
            var plots = project.reviewablePlots().stream()
                .filter(plot -> !reviewChoices(plot).isEmpty())
                .map(ReviewPlot::new).toArray(ReviewPlot[]::new);
            if (plots.length == 0)
                throw new IOException("Open a saved Frontage world with an eligible City A shop.");
            var plot = (ReviewPlot) JOptionPane.showInputDialog(frame, "Choose the exact City A plot",
                "Review a City A edit", JOptionPane.QUESTION_MESSAGE, null, plots, plots[0]);
            if (plot == null) return;
            var choices = reviewChoices(plot.key()).toArray(ReviewChoice[]::new);
            if (choices.length == 0) throw new IOException("The selected plot has no eligible edit.");
            var selected = (ReviewChoice) JOptionPane.showInputDialog(frame,
                "Choose an approved wall replacement or doorway opening", "Review a City A edit",
                JOptionPane.QUESTION_MESSAGE, null, choices, choices[0]);
            if (selected == null) return;
            HostCitySceneSelection review;
            String kind;
            if (selected.edit() instanceof CityOpeningEdit opening) {
                review = project.prepareOpeningReview(opening);
                kind = "doorway";
                if (JOptionPane.showConfirmDialog(frame, summarizeFacade(review), "Review south doorway",
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.INFORMATION_MESSAGE) != JOptionPane.OK_OPTION) return;
            } else {
                review = project.prepareFacadeReview((CityFacadeEdit)selected.edit());
                kind = "facade";
            }
            var chooser = facadeChooser("Export selected City A edit and exact saved geometry");
            String name = "city-A-" + kind + "-" + plot.key().x() + "-" + plot.key().z() + "-"
                + review.revision().substring(0, 12) + ".city-review.zip";
            chooser.setSelectedFile(project.documentPath().resolveSibling(name).toFile());
            if (chooser.showSaveDialog(frame) != JFileChooser.APPROVE_OPTION) return;
            Path output = chooser.getSelectedFile().toPath();
            project.exportFacadeReview(output, review);
            status.setText("City A review exported  ·  " + output.getFileName());
        } catch (IOException | RuntimeException failure) {
            JOptionPane.showMessageDialog(frame, failure.getMessage(), "Cannot export City A review",
                JOptionPane.ERROR_MESSAGE);
        }
    }

    private void exportParcelFitReview() {
        try {
            var review = project.prepareParcelFitReview();
            if (JOptionPane.showConfirmDialog(frame, summarizeFacade(review), "Review the fitted parcels",
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.INFORMATION_MESSAGE) != JOptionPane.OK_OPTION)
                return;
            var chooser = facadeChooser("Export both fitted City A parcels");
            String name = "city-A-fitted-shop-freight-" + review.revision().substring(0, 12) + ".city-review.zip";
            chooser.setSelectedFile(project.documentPath().resolveSibling(name).toFile());
            if (chooser.showSaveDialog(frame) != JFileChooser.APPROVE_OPTION) return;
            Path output = chooser.getSelectedFile().toPath();
            project.exportFacadeReview(output, review);
            status.setText("Fitted shop and freight terminal review exported");
        } catch (IOException | RuntimeException failure) {
            JOptionPane.showMessageDialog(frame, failure.getMessage(),
                "Cannot export fitted City A parcels", JOptionPane.ERROR_MESSAGE);
        }
    }

    private static String summarizeFacade(HostCitySceneSelection selection) {
        if (selection.edit() instanceof CityParcelFit fit) {
            String width = fit.widenedSouthDoor() ? "2 m widened" : "1 m seeded";
            return "Reference shop at (6, 18) and freight terminal at (18, 4)"
                + "\nThe fitted kits use the existing 3 m bays, stair routes and upstairs rooms."
                + "\nShop south doorway: " + width + ". Freight keeps its east doorway and loading approach.";
        }
        String description = new ReviewPlot(selection.manifest().plot()) + "\n" + new ReviewChoice(selection.edit());
        if (selection.edit() instanceof CityOpeningEdit)
            description += "\nGround-floor passage widens eastward from 1 m to 2 m, with 2.10 m of head clearance."
                + "\nMovement and line of sight open on the widened side. The west jamb remains.";
        return description;
    }

    private void activateFacadeReview() {
        var chooser = facadeChooser("Open reviewed City A edit ZIP");
        if (chooser.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
        try {
            Path bundle = chooser.getSelectedFile().toPath();
            var reviewed = project.readFacadeReview(bundle);
            var active = project.activeFacadeSelection();
            String current = active == null ? "Seeded City A" : summarizeFacade(active);
            String message = "Apply on next host start:\n" + summarizeFacade(reviewed)
                + "\n\nCurrent selection:\n" + current
                + "\n\nWorld file: " + project.facadeSelectionPath()
                + "\nRestart the host to load this reviewed edit.";
            if (JOptionPane.showConfirmDialog(frame, message, "Confirm City A edit selection",
                JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.YES_OPTION) return;
            project.activateFacadeReview(bundle, reviewed.revision(), active == null ? null : active.revision());
            status.setText("City A edit selected  ·  takes effect on next host start");
        } catch (IOException | RuntimeException failure) {
            JOptionPane.showMessageDialog(frame, failure.getMessage(), "Cannot select City A edit",
                JOptionPane.ERROR_MESSAGE);
        }
    }

    private void clearFacadeSelection() {
        try {
            var active = project.activeFacadeSelection();
            if (active == null) {
                status.setText("Seeded City A is already selected");
                return;
            }
            String message = "Remove this selection?\n" + summarizeFacade(active)
                + "\n\nSeeded City A loads on the next host start.";
            if (JOptionPane.showConfirmDialog(frame, message, "Confirm seeded City A restoration",
                JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.YES_OPTION) return;
            project.clearFacadeSelection(active.revision());
            status.setText("Seeded City A selected  ·  takes effect on next host start");
        } catch (IOException | RuntimeException failure) {
            JOptionPane.showMessageDialog(frame, failure.getMessage(), "Cannot restore seeded City A",
                JOptionPane.ERROR_MESSAGE);
        }
    }

    private void reload(){
        int result=JOptionPane.showConfirmDialog(frame,"Discard unsaved changes and reload?",
            "Reload scene",JOptionPane.YES_NO_OPTION);
        if(result!=JOptionPane.YES_OPTION)return;
        try{
            project.load();project.reloadWater();selectedId=null;
            history=new EditorHistory<>(project,80);
            if(waterPanel!=null)waterPanel.setModel(project.water());
            refresh();status.setText("Reloaded authored scene and water");
        }catch(IOException failure){JOptionPane.showMessageDialog(frame,
            failure.getMessage(),"Cannot reload scene",JOptionPane.ERROR_MESSAGE);}
    }
    private JButton action(String name,Runnable callback){
        return skin.button(name,callback);
    }
    private JPanel modelPalette() {
        var details = new JTextArea("Search by model, source, role or availability.", 5, 24);
        details.setEditable(false);
        details.setLineWrap(true);
        details.setWrapStyleWord(true);
        details.getAccessibleContext().setAccessibleName("Selected model provenance");
        var search = new EditorPalettePanel(project, asset -> {
            sourceAsset = project.sourceDetails(asset);
            details.setText(sourceAsset.details());
            details.setCaretPosition(0);
            if (placeButton != null)
                placeButton.setEnabled(sourceAsset.state() == EditorAssetCatalog.State.PLACEABLE);
        });
        var panel = skin.panel(new BorderLayout(0, 4));
        panel.add(search, BorderLayout.CENTER);
        panel.add(new JScrollPane(details), BorderLayout.SOUTH);
        return panel;
    }

    private void show(){
        if(frame!=null){frame.toFront();return;}
        // The portable EditorPalettePanel/EditorHistory still own editor logic;
        // our host applies the ORIGINAL heyheythere source to native widgets.
        skin=new PsxHorrorSwingSkin();
        frame=new JFrame("LEVEL EDITOR KIT / THE MALEFIC VEIL");
        frame.setDefaultCloseOperation(JFrame.HIDE_ON_CLOSE);
        frame.setLayout(new BorderLayout(4,4));
        rows=new DefaultListModel<>();
        objects=new JList<>(rows);
        objects.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        objects.addListSelectionListener(e->{
            if(e.getValueIsAdjusting()||objects.getSelectedValue()==null)return;
            selectedId=objects.getSelectedValue().id();
            if(selectedId.equals("generated-city-A"))return;
            MaleficEditorProject.Placement chosen=project.get(selectedId);
            x.setValue(chosen.x());z.setValue(chosen.z());
            height.setValue(chosen.elevation());yaw.setValue(chosen.yaw());
            scale.setValue(chosen.scale());
        });
        JPanel content=skin.panel(new BorderLayout(4,4));
        JSplitPane split=new JSplitPane(JSplitPane.VERTICAL_SPLIT,
            new JScrollPane(objects), modelPalette());
        split.setResizeWeight(.28);
        waterPanel=new WaterEditorPanel(project.water(),()->{
            View camera=view.get();
            return new WaterEditorPanel.Origin(
                camera.x()+Math.cos(camera.yaw())*5,camera.waterY(),
                camera.z()+Math.sin(camera.yaw())*5);
        },()->{
            try{project.saveWater(waterPanel.model().document().revision());
                status.setText("Saved "+project.waterDocumentPath().getFileName());
            }catch(IOException failure){JOptionPane.showMessageDialog(frame,
                failure.getMessage(),"Cannot save water document",JOptionPane.ERROR_MESSAGE);}
        });
        JTabbedPane tabs=new JTabbedPane();
        JPanel geometryTab=skin.panel(new BorderLayout(4,4));
        geometryTab.add(split,BorderLayout.CENTER);
        legacyImport=action("Import legacy geometry",this::importLegacyGeometry);
        JPanel geometryActions=skin.panel(new GridLayout(0,1,3,3));
        geometryActions.add(action("Place shop assembly",()->addPilot(CityEditorPilot.Kind.SHOP,"shop")));
        geometryActions.add(action("Place warehouse assembly",()->addPilot(CityEditorPilot.Kind.WAREHOUSE,"warehouse")));
        geometryActions.add(action("Export plot review",this::exportPlotReview));
        geometryActions.add(legacyImport);
        geometryTab.add(geometryActions,BorderLayout.SOUTH);
        tabs.addTab("SOURCE MODELS",geometryTab);
        JPanel facadeTab = skin.panel(new BorderLayout(4, 4));
        JPanel facadeActions = skin.panel(new GridLayout(0, 1, 3, 3));
        facadeActions.add(action("Export fitted shop and freight terminal", this::exportParcelFitReview));
        facadeActions.add(action("Export facade or doorway review", this::exportFacadeReview));
        facadeActions.add(action("Activate reviewed edit", this::activateFacadeReview));
        facadeActions.add(action("Restore seeded City A", this::clearFacadeSelection));
        facadeTab.add(facadeActions, BorderLayout.NORTH);
        facadeTab.add(new JLabel("<html>Save geometry before exporting a City A review."
            + "<br>Activate the review ZIP to load the edit on the next host start.</html>"), BorderLayout.CENTER);
        tabs.addTab("CITY REVIEWS", facadeTab);
        JPanel waterTab=skin.panel(new BorderLayout(4,4));
        JPanel waterActions=skin.panel(new GridLayout(2,2,3,3));
        waterActions.add(action("Move selected water to camera",()->{
            View camera=view.get();
            operation("Water relocated",()->project.moveSelectedWaterTo(
                camera.x()+Math.cos(camera.yaw())*5,
                camera.z()+Math.sin(camera.yaw())*5));
        }));
        waterActions.add(action("Copy water to camera",()->{
            View camera=view.get();
            operation("Water copied",()->project.duplicateSelectedWaterTo(
                camera.x()+Math.cos(camera.yaw())*5,
                camera.z()+Math.sin(camera.yaw())*5));
        }));
        waterActions.add(action("Undo water edit",()->
            operation("Water undo",project::undoWaterEdit)));
        waterActions.add(action("Redo water edit",()->
            operation("Water redo",project::redoWaterEdit)));
        waterTab.add(waterActions,BorderLayout.NORTH);
        waterTab.add(action("Export SAVED water to selected host world",
            this::exportWaterToHost),BorderLayout.SOUTH);
        waterTab.add(waterPanel,BorderLayout.CENTER);
        tabs.addTab("WATER SURFACES",waterTab);
        content.add(tabs,BorderLayout.CENTER);
        frame.add(content,BorderLayout.CENTER);
        JPanel inspector=skin.panel(new BorderLayout(3,3));
        inspector.add(fields(),BorderLayout.NORTH);
        JPanel controls=skin.panel(new GridLayout(2,4,3,3));
        placeButton=action("Place",this::place);
        placeButton.setEnabled(false);
        controls.add(placeButton);
        controls.add(action("Apply",this::modify));
        controls.add(action("Delete",this::delete));
        controls.add(action("Undo",()->operation("Undo",()->{
            if(!history.undo())throw new IllegalStateException("Nothing to undo");
        })));
        controls.add(action("Redo",()->operation("Redo",()->{
            if(!history.redo())throw new IllegalStateException("Nothing to redo");
        })));
        controls.add(action("Save geometry",this::save));
        controls.add(action("Reload",this::reload));
        controls.add(action("Camera",()->{
            View c=view.get();x.setValue(c.x());z.setValue(c.z());
        }));
        inspector.add(controls,BorderLayout.CENTER);
        status=new JLabel("Choose a Placeable model or select a layer object");
        inspector.add(status,BorderLayout.SOUTH);
        frame.add(inspector,BorderLayout.SOUTH);
        skin.style(frame.getContentPane());
        frame.setSize(410,690);
        frame.setLocationByPlatform(true);
        refresh();
        frame.setVisible(true);
    }
    private JButton legacyImport;
    private void refresh(){
        if(legacyImport!=null)legacyImport.setVisible(project.canImportLegacyGeometry());
        if(rows==null)return;
        List<EditorProject.Node> nodes=project.hierarchy();
        rows.clear();
        int selection=-1,index=0;
        for(EditorProject.Node n:nodes){
            rows.addElement(n);
            if(n.id().equals(selectedId))selection=index;
            index++;
        }
        if(selection>=0)objects.setSelectedIndex(selection);
    }
    /** Viewport picking targets only authored layer objects. */
    public void select(String id){
        SwingUtilities.invokeLater(()->{
            selectedId=id;refresh();if(frame!=null)frame.toFront();
        });
    }
    public void focus(){SwingUtilities.invokeLater(()->{if(frame!=null)frame.toFront();});}
    public void close(){
        SwingUtilities.invokeLater(()->{if(frame!=null){frame.dispose();frame=null;}});
    }
}
