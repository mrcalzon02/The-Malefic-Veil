package veil.gpu;

import com.badlogic.gdx.ApplicationAdapter;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.InputAdapter;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.PixmapIO;
import com.badlogic.gdx.graphics.g2d.SpriteBatch;
import com.badlogic.gdx.math.Matrix4;
import javax.swing.SwingUtilities;
import veil.*;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.*;

/**
 * One native OpenGL window from initial logo to authoritative gameplay.
 * The actual city renderer runs behind all launcher controls, not a wallpaper.
 * Solo/host/join/create/load/class selection never uses Swing modal dialogs.
 */
public final class GpuFrontEnd extends ApplicationAdapter {
    public enum Screen { HOME,WORLDS,CREATE,LOAD,JOIN,FACTION,CLASS,VIDEO,AUDIO,CONTROLS,CREDITS,CONNECTING }
    private record Entry(String label,Runnable action,Runnable previous,Runnable next,String textField){}
    private static final int W=640,H=400,START_Y=307,ROW=24;
    private final boolean smoke,flowSmoke,harrowerFlow;
    private double skitterStartX,skitterStartZ;
    private GpuKenneyPreview backdrop;
    private GpuKenneyPreview gameRenderer;
    private PsxHorrorMenu skin;
    private GpuItemPortraits modelPortraits;
    private long menuTicks;
    private SpriteBatch ui;
    private InputAdapter typing;
    private GpuClientSettings settings;
    private GpuAudioBus audio;
    private Screen screen=Screen.HOME;
    private Screen backFromOptions=Screen.HOME;
    private final List<Entry> entries=new ArrayList<>();
    private final List<WorldCreationConfig> saves=new ArrayList<>();
    private int selected,loadOffset,frames,gameFrames;
    private boolean replaceFieldOnType=true;
    private final java.util.concurrent.atomic.AtomicInteger connectionAttempt=
        new java.util.concurrent.atomic.AtomicInteger();
    private volatile int readyAttempt,failedAttempt;
    private String mode="solo",worldName="New Settlement",seedText="";
    private String enemy="normal",loot="normal",address="127.0.0.1",portText="7777";
    private int ai=6,capacity=12;
    private boolean hardcore;
    private hbnet.LocalProfile network;
    private int networkPage,networkOffset,selectedServer=-1,selectedFriend=-1;
    private boolean secureJoin=true,exportArmed;
    private String roomSecret="",serverFingerprint="",friendCard="",friendLabel="",friendNotes="";
    private WorldCreationConfig chosenWorld;
    private CharacterRoster.Faction faction=CharacterRoster.Faction.THE_UNRAVELED;
    private volatile MaleficVeil ready;
    private MaleficVeil readyGame;
    private volatile Throwable failed;
    private String message="Select a mode. One game window; no external setup dialogs.";
    public GpuFrontEnd(){this(false,false);}
    public GpuFrontEnd(boolean smoke){this(smoke,false);}
    public GpuFrontEnd(boolean smoke,boolean flowSmoke){
        this.smoke=smoke;this.flowSmoke=flowSmoke;
        harrowerFlow=flowSmoke&&Boolean.getBoolean("veil.smoke.harrower");
    }
    public Screen screen(){return screen;}

    @Override public void create(){
        DesktopDiagnostics.install("desktop");
        DesktopDiagnostics.note("UNIFIED_GPU_MAIN_MENU");
        settings=GpuClientSettings.load();
        try{network=new hbnet.LocalProfile(java.nio.file.Path.of(System.getProperty("hbnet.profile",System.getProperty("user.home")+"/.malefic-veil/network")));}
        catch(Exception invalid){message="Local network profile requires recovery (NET-20)";}
        ui=new SpriteBatch();
        skin=new PsxHorrorMenu(true);
        modelPortraits=new GpuItemPortraits();
        backdrop=GpuKenneyPreview.menuBackdrop(20261020);
        backdrop.clientSettings(settings);
        backdrop.create();
        audio=new GpuAudioBus(settings);
        audio.open();
        applyVideo();
        typing=new InputAdapter(){
            @Override public boolean keyDown(int key){
                if(key==Input.Keys.V&&(Gdx.input.isKeyPressed(Input.Keys.CONTROL_LEFT)||Gdx.input.isKeyPressed(Input.Keys.CONTROL_RIGHT))&&selected>=0&&selected<entries.size()){
                    String field=entries.get(selected).textField();if(field!=null){String value=Gdx.app.getClipboard().getContents();if(value==null||value.length()>fieldLimit(field)||value.chars().anyMatch(c->c<32||c>126)){note("Invalid printable ASCII input (NET-01)");return true;}setText(field,value);replaceFieldOnType=false;return true;}
                }
                if((key==Input.Keys.A)&&
                    (Gdx.input.isKeyPressed(Input.Keys.CONTROL_LEFT)||
                     Gdx.input.isKeyPressed(Input.Keys.CONTROL_RIGHT)) &&
                    selected>=0&&selected<entries.size()){
                    String field=entries.get(selected).textField();
                    if(field!=null){setText(field,"");replaceFieldOnType=false;return true;}
                }
                return false;
            }
            @Override public boolean keyTyped(char character){
                if(screen!=Screen.CREATE&&screen!=Screen.JOIN)return false;
                if(selected<0||selected>=entries.size())return false;
                String field=entries.get(selected).textField();
                if(field==null)return false;
                String val=getText(field);
                if(character=='\b'||character==127){
                    if(replaceFieldOnType){
                        setText(field,"");
                        replaceFieldOnType=false;
                    }else if(!val.isEmpty())setText(field,val.substring(0,val.length()-1));
                    return true;
                }
                if(character>=32&&character<=126&&val.length()<fieldLimit(field)){
                    setText(field,(replaceFieldOnType?"":val)+character);
                    replaceFieldOnType=false;
                    return true;
                }
                return false;
            }
        };
        Gdx.input.setInputProcessor(typing);
        rebuild();
    }
    private static int fieldLimit(String key){return switch(key){case "address"->253;case "port"->5;case "password"->128;case "fingerprint"->64;case "card"->4096;case "notes"->256;default->64;};}
    private static String masked(String value){return "*".repeat(Math.min(32,value.length()));}
    private interface NetworkAction{void run()throws Exception;}
    private void networkAction(NetworkAction action){try{action.run();rebuild(false);}catch(Exception invalid){note("Network action unavailable; check private input (NET-04)");}}
    private void networkEntries(){
        if(network==null){item("LOCAL PROFILE RECOVERY REQUIRED",()->{});item("BACK",()->gotoScreen(Screen.HOME));return;}
        if(networkPage==0){
            edit("HOST / IP: "+masked(address)+"_","address");edit("PORT: "+masked(portText)+"_","port");
            edit("FINGERPRINT: "+masked(serverFingerprint)+"_","fingerprint");edit("ROOM KEY: "+masked(roomSecret)+"_","password");
            item("TRANSPORT: "+(secureJoin?"PINNED TLS":"TRUSTED LAN (UNENCRYPTED)"),()->{secureJoin=!secureJoin;rebuild(false);});
            item("STREAM SAFE: "+(network.streamSafe()?"ON":"OFF"),()->networkAction(()->network.streamSafe(!network.streamSafe())));
            item("SAVED SERVERS",()->{networkPage=1;networkOffset=0;rebuild();});item("FRIENDS",()->{networkPage=2;networkOffset=0;rebuild();});
            item("SELECT FACTION",()->networkAction(()->{hbnet.Hbnet.host(address);hbnet.Hbnet.port(portText);if(secureJoin){hbnet.Hbnet.pin(serverFingerprint);hbnet.Hbnet.password(roomSecret.toCharArray());}chosenWorld=null;gotoScreen(Screen.FACTION);}));
            item("BACK",()->gotoScreen(Screen.HOME));return;
        }
        if(networkPage==1){
            var saved=network.servers();for(int n=networkOffset;n<Math.min(saved.size(),networkOffset+4);n++){final int at=n;var server=saved.get(n);item(network.serverLabel(server,n),()->{selectedServer=at;address=server.host();portText=Integer.toString(server.port());serverFingerprint=server.pin();friendLabel=server.label();secureJoin=true;networkPage=0;rebuild();});}
            edit("PRIVATE LABEL: "+masked(friendLabel)+"_","label");
            item("SAVE / EDIT CURRENT ENDPOINT",()->networkAction(()->network.server(selectedServer>=0&&selectedServer<saved.size()?saved.get(selectedServer).id():null,friendLabel,address,hbnet.Hbnet.port(portText),serverFingerprint)));
            item("FAVORITE SELECTED",()->networkAction(()->{if(selectedServer>=0&&selectedServer<saved.size())network.favoriteServer(saved.get(selectedServer).id(),!saved.get(selectedServer).favorite());}));
            item("REMOVE SELECTED",()->networkAction(()->{if(selectedServer>=0&&selectedServer<saved.size()){network.removeServer(saved.get(selectedServer).id());selectedServer=-1;}}));
            if(saved.size()>4)item("MORE / FIRST",()->{networkOffset=networkOffset+4<saved.size()?networkOffset+4:0;rebuild();});
        }else if(networkPage==2){
            var contacts=network.friends();for(int n=networkOffset;n<Math.min(contacts.size(),networkOffset+4);n++){final int at=n;var friend=contacts.get(n);item(network.friendLabel(friend,n)+" / "+friend.state(),()->{selectedFriend=at;friendLabel=friend.label();friendNotes=friend.notes();networkPage=3;rebuild();});}
            edit("CARD / INVITE: "+masked(friendCard)+"_","card");edit("PRIVATE LABEL: "+masked(friendLabel)+"_","label");
            item("IMPORT CARD / SIGNED INVITE",()->networkAction(()->{if(friendCard.startsWith("HBI1.")){var invite=hbnet.Invitation.parse(friendCard,"malefic-veil");address=invite.host();portText=Integer.toString(invite.port());serverFingerprint=invite.fingerprint();secureJoin=true;networkPage=0;}else network.importCard(friendCard,friendLabel);friendCard="";}));
            item(exportArmed?"CONFIRM PRIVATE COPY OF OWN CARD":"EXPORT OWN CARD (PRIVATE CLIPBOARD)",()->networkAction(()->{if(!exportArmed){exportArmed=true;note("Clipboard / other apps may be captured. Select again to confirm.");}else{Gdx.app.getClipboard().setContents(network.identity.card());exportArmed=false;note("Private card copied. Presence is unknown until directly observed.");}}));
            if(contacts.size()>4)item("MORE / FIRST",()->{networkOffset=networkOffset+4<contacts.size()?networkOffset+4:0;rebuild();});
        }else{
            var contacts=network.friends();if(selectedFriend<0||selectedFriend>=contacts.size()){networkPage=2;networkEntries();return;}var friend=contacts.get(selectedFriend);
            edit("PRIVATE LABEL: "+masked(friendLabel)+"_","label");edit("PRIVATE NOTES: "+masked(friendNotes)+"_","notes");
            item("SAVE NAME / NOTES / FAVORITE",()->networkAction(()->network.edit(friend.id(),friendLabel,friendNotes,!friend.favorite())));
            for(var state:hbnet.LocalProfile.ContactState.values())item(state==hbnet.LocalProfile.ContactState.PENDING?"UNBLOCK TO PENDING":state.name(),()->networkAction(()->network.state(friend.id(),state)));
            item("REMOVE CONTACT",()->networkAction(()->{network.removeFriend(friend.id());networkPage=2;}));
            item("PRESENCE: UNKNOWN / LAST DIRECT OBSERVATION",()->note("No global friend tracking or arbitrary offline join is available."));
        }
        item("BACK",()->{networkPage=0;rebuild();});
    }
    private String getText(String key){return switch(key){
        case "world"->worldName;case "seed"->seedText;
        case "address"->address;case "port"->portText;case "password"->roomSecret;case "fingerprint"->serverFingerprint;case "card"->friendCard;case "label"->friendLabel;case "notes"->friendNotes;
        default->throw new IllegalArgumentException("Unknown input");
    };}
    private void setText(String key,String value){
        switch(key){
            case "world"->worldName=value;case "seed"->seedText=value;
            case "address"->address=value;case "port"->portText=value;case "password"->roomSecret=value;case "fingerprint"->serverFingerprint=value;case "card"->friendCard=value;case "label"->friendLabel=value;case "notes"->friendNotes=value;
            default->throw new IllegalArgumentException("Unknown input");
        }
        rebuild(false);
    }
    private void gotoScreen(Screen next){
        if(audio!=null&&screen!=next)audio.panel();
        screen=next;selected=0;rebuild();
        message=switch(next){
            case HOME -> "Select a mode. All setup stays in this window.";
            case WORLDS -> "Create a new world or resume existing host data.";
            case CREATE -> "Enter world name/seed; arrows change rule values.";
            case LOAD -> "Select an existing world using its saved host rules.";
            case JOIN -> "Enter server IP and port, then choose your character.";
            case FACTION -> "Faction is permanent for this character's session.";
            case CLASS -> faction==CharacterRoster.Faction.THE_BEGOTTEN?
                "Harrower can use Skitter with F in play.":"Select a class for this faction.";
            case VIDEO,AUDIO,CONTROLS -> "Left/right change values. Save before leaving.";
            case CREDITS -> "Licensed original PSX UI art by heyheythere.";
            case CONNECTING -> "Connecting... ESC or Cancel returns to classes.";
        };
    }
    private void note(String value){
        message=hbnet.Privacy.enabled?(value.contains("NET-")?
            "Operation unavailable (NET-04)":"Private session update (Stream Safe)"):value;
        if(audio!=null){
            String signal=value.toUpperCase(Locale.ROOT);
            if(signal.startsWith("CANNOT")||signal.startsWith("NO EXISTING")||
               signal.contains("INVALID")||signal.contains("UNAVAILABLE"))audio.reject();
            else if(signal.startsWith("CREATED")||signal.startsWith("CLIENT OPTIONS SAVED"))
                audio.confirm();
        }
        System.out.println("GPU_MENU_UPDATE");
    }
    private void item(String label,Runnable action){
        entries.add(new Entry(label,action,null,null,null));
    }
    private void edit(String label,String key){
        entries.add(new Entry(label,()->note("Type directly; Backspace deletes."),
            null,null,key));
    }
    private void adjustable(String label,Runnable backwards,Runnable forwards){
        entries.add(new Entry(label,forwards,backwards,forwards,null));
    }
    private void rebuild(){rebuild(true);}
    private void rebuild(boolean reset){
        int old=selected;entries.clear();
        switch(screen){
            case HOME -> {
                item("SINGLE PLAYER",()->worldMode("solo"));
                item("HOST LOCAL / LAN MULTIPLAYER",()->worldMode("multi"));
                item("JOIN MULTIPLAYER HOST",()->{
                    mode="join";chosenWorld=null;gotoScreen(Screen.JOIN);
                });
                item("LEVEL EDITOR (DEV)",()->worldMode("editor"));
                item("OPTIONS",()->{backFromOptions=Screen.HOME;gotoScreen(Screen.VIDEO);});
                item("CREDITS",()->gotoScreen(Screen.CREDITS));
                item("QUIT GAME",()->Gdx.app.exit());
            }
            case WORLDS -> {
                item("CREATE NEW WORLD",()->gotoScreen(Screen.CREATE));
                item("LOAD / CONTINUE WORLD",this::showSaves);
                item("BACK",()->gotoScreen(Screen.HOME));
            }
            case CREATE -> {
                edit("WORLD NAME: "+(hbnet.Privacy.enabled?masked(worldName):worldName)+"_", "world");
                edit("SEED (BLANK=RANDOM): "+seedText+"_", "seed");
                adjustable("MODE: "+(hardcore?"HARDCORE":"NORMAL")+
                    " < >",()->{hardcore=!hardcore;rebuild(false);},
                    ()->{hardcore=!hardcore;rebuild(false);});
                adjustable("ENEMY DENSITY: "+enemy+" < >",()->cycleEnemy(-1),()->cycleEnemy(1));
                adjustable("RESOURCE LOOT: "+loot+" < >",()->cycleLoot(-1),()->cycleLoot(1));
                adjustable("AI POPULATION: "+ai+" < >",()->stepAi(-1),()->stepAi(1));
                if(mode.equals("multi"))
                    adjustable("MAX PLAYERS: "+capacity+" < >",()->stepCap(-1),()->stepCap(1));
                item("CREATE AND CONTINUE",this::createWorld);
                item("BACK",()->gotoScreen(Screen.WORLDS));
            }
            case LOAD -> {
                int stop=Math.min(saves.size(),loadOffset+9);
                for(int i=loadOffset;i<stop;i++){
                    WorldCreationConfig found=saves.get(i);
                    item(found.worldName()+"  "+(found.hardcore()?"HC ":"")+
                        found.seed(),()->{chosenWorld=found;afterWorld();});
                }
                if(loadOffset>0)item("PREVIOUS WORLDS",()->{loadOffset=Math.max(0,loadOffset-9);rebuild();});
                if(loadOffset+9<saves.size())
                    item("MORE WORLDS",()->{loadOffset+=9;rebuild();});
                item("BACK",()->gotoScreen(Screen.WORLDS));
            }
            case JOIN -> networkEntries();
            case FACTION -> {
                for(CharacterRoster.Faction f:CharacterRoster.Faction.values())
                    item(f.display.toUpperCase(Locale.ROOT),()->{
                        faction=f;gotoScreen(Screen.CLASS);
                    });
                item("BACK",()->gotoScreen(mode.equals("join")?Screen.JOIN:Screen.WORLDS));
            }
            case CLASS -> {
                for(FactionClasses.Role role:FactionClasses.faction(faction)){
                    item(role.name().toUpperCase(Locale.ROOT)+
                        (role.primaryOnly()?" / SKITTER":role.playable()?"":" [UNAVAILABLE]"),()->{
                        if(!role.playable()){note("Class unavailable: "+role.purpose());return;}
                        startGame(role);
                    });
                }
                item("CHANGE FACTION",()->gotoScreen(Screen.FACTION));
            }
            case VIDEO -> {
                adjustable("VIEW DISTANCE: "+settings.distance+" M",
                    ()->changeView(-10),()->changeView(10));
                adjustable("FIELD OF VIEW: "+settings.fieldOfView+" DEG",
                    ()->changeFov(-5),()->changeFov(5));
                adjustable("LOCAL LIGHTS: "+settings.lights,
                    ()->changeLights(-1),()->changeLights(1));
                adjustable("WINDOW SIZE: "+GpuClientSettings.WINDOWS[settings.windowSize][0]+
                    "X"+GpuClientSettings.WINDOWS[settings.windowSize][1],
                    ()->changeWindow(-1),()->changeWindow(1));
                adjustable("FULLSCREEN: "+(settings.fullscreen?"YES":"NO"),
                    this::toggleFullscreen,this::toggleFullscreen);
                adjustable("VSYNC: "+(settings.vsync?"ON":"OFF"),
                    this::toggleVsync,this::toggleVsync);
                item("AUDIO OPTIONS",()->gotoScreen(Screen.AUDIO));
                item("CONTROL OPTIONS",()->gotoScreen(Screen.CONTROLS));
                item("SAVE & RETURN",this::saveSettings);
            }
            case AUDIO -> {
                adjustable("MASTER VOLUME: "+settings.master+"%",
                    ()->sound("master",-5),()->sound("master",5));
                adjustable("MUSIC VOLUME: "+settings.music+"%",
                    ()->sound("music",-5),()->sound("music",5));
                adjustable("SFX VOLUME: "+settings.effects+"%",
                    ()->sound("effects",-5),()->sound("effects",5));
                adjustable("AMBIENCE VOLUME: "+settings.ambience+"%",
                    ()->sound("ambience",-5),()->sound("ambience",5));
                adjustable("UI VOLUME: "+settings.ui+"%",
                    ()->sound("ui",-5),()->sound("ui",5));
                adjustable("VOICE VOLUME: "+settings.voice+"%",
                    ()->sound("voice",-5),()->sound("voice",5));
                item("VIDEO OPTIONS",()->gotoScreen(Screen.VIDEO));
                item("SAVE & RETURN",this::saveSettings);
            }
            case CONTROLS -> {
                adjustable("MOUSE SENSITIVITY: "+settings.sensitivity+"%",
                    ()->{settings.sensitivity=Math.max(20,settings.sensitivity-10);rebuild(false);},
                    ()->{settings.sensitivity=Math.min(200,settings.sensitivity+10);rebuild(false);});
                adjustable("INVERT VERTICAL LOOK: "+(settings.invertY?"YES":"NO"),
                    ()->{settings.invertY=!settings.invertY;rebuild(false);},
                    ()->{settings.invertY=!settings.invertY;rebuild(false);});
                item("VIDEO OPTIONS",()->gotoScreen(Screen.VIDEO));
                item("SAVE & RETURN",this::saveSettings);
            }
            case CREDITS -> {
                item("PSX HORROR UI FREE / HEYHEYTHERE",()->note("Art: heyheythere (CC BY 4.0)"));
                item("KENNEY RETRO URBAN / CC0",()->note("Art: Kenney (CC0)"));
                item("MUSIC: COLD UNRESOLVED DRONE",()->note("User-provided audio (Drive source)"));
                item("BACK",()->gotoScreen(Screen.HOME));
            }
            case CONNECTING -> {
                item("CONNECTING TO AUTHORITATIVE HOST...",()->{});
                item("CANCEL CONNECTION",this::cancelConnection);
            }
        }
        selected=reset?0:Math.min(Math.max(0,old),entries.size()-1);
        if(reset)replaceFieldOnType=true;
    }
    private void worldMode(String next){
        mode=next;chosenWorld=null;gotoScreen(Screen.WORLDS);
    }
    private void showSaves(){
        try{
            saves.clear();
            String kind=mode.equals("multi")?"multi":"solo";
            saves.addAll(WorldCreationConfig.list().stream()
                .filter(w->w.hostType().equals(kind)).toList());
            if(saves.isEmpty()){note("No existing "+kind+" worlds; create a new one.");return;}
            loadOffset=0;gotoScreen(Screen.LOAD);
        }catch(IOException invalid){note("Cannot list saved worlds: "+invalid.getMessage());}
    }
    private void createWorld(){
        try{
            long seed=seedText.isBlank()?new SecureRandom().nextLong():
                Long.parseLong(seedText.trim());
            String type=mode.equals("multi")?"multi":"solo";
            WorldCreationConfig config=new WorldCreationConfig(worldName.trim(),seed,
                hardcore,type,enemy,loot,type.equals("multi")?capacity:1,ai);
            config.saveNew();
            chosenWorld=config;
            note("Created persistent world: "+config.worldName());
            afterWorld();
        }catch(IOException|IllegalArgumentException invalid){
            note("Cannot create world: "+invalid.getMessage());
        }
    }
    private void afterWorld(){
        if(mode.equals("editor")){
            beginEditor(chosenWorld);return;
        }
        gotoScreen(Screen.FACTION);
    }
    private void startGame(FactionClasses.Role role){
        if(screen==Screen.CONNECTING)return;
        try{
            if(!flowSmoke)PsxCharacterMeshes.requireCompleteForPlay();
            final int port=mode.equals("join")?Integer.parseInt(portText):0;
            MaleficVeil.GpuLaunch request=new MaleficVeil.GpuLaunch(
                mode.equals("join")?null:chosenWorld,
                mode.equals("join")?address:null,port,faction,role,
                mode.equals("join")&&secureJoin?new hbnet.Hbnet.Client(serverFingerprint,"malefic-veil",java.util.Objects.requireNonNull(network).identity,roomSecret.toCharArray()):null);
            gotoScreen(Screen.CONNECTING);
            note("Connecting to authoritative world...");
            final int ticket=connectionAttempt.incrementAndGet();
            ready=null;failed=null;
            Thread worker=new Thread(()->{
                try{
                    final MaleficVeil[] result={null};
                    SwingUtilities.invokeAndWait(()->{
                        try {
                            result[0]=MaleficVeil.createGpuSession(request);
                            if (flowSmoke && !result[0].gpuFrame().notice().isBlank()) {
                                result[0].gpuShutdown();
                                throw new IllegalStateException("Gameplay started with an unsolicited notice");
                            }
                        } catch (IOException failure) {
                            throw new RuntimeException(failure);
                        }
                    });
                    if(ticket!=connectionAttempt.get()){
                        if(result[0]!=null)result[0].gpuShutdown();
                    }else{
                        readyAttempt=ticket;
                        ready=result[0];
                    }
                }catch(Exception failure){
                    if(ticket==connectionAttempt.get()){
                        failedAttempt=ticket;failed=failure;
                    }
                }
            },"veil-session-bootstrap");
            worker.setDaemon(true);worker.start();
        }catch(RuntimeException invalid){note("Cannot start game: "+invalid.getMessage());}
    }
    /** Cancel never blocks GPU rendering or turns into another system dialog.
     * A late connection is closed immediately rather than attached to the UI. */
    private void cancelConnection(){
        connectionAttempt.incrementAndGet();
        ready=null;failed=null;
        note("Connection cancelled.");
        gotoScreen(Screen.CLASS);
    }
    private void beginEditor(WorldCreationConfig world){
        switchView(GpuKenneyPreview.editableWorld(world));
    }
    private void switchView(GpuKenneyPreview view){
        if(audio!=null)audio.inGame();
        if(backdrop!=null){backdrop.dispose();backdrop=null;}
        if(skin!=null){skin.close();skin=null;}
        if(ui!=null){ui.dispose();ui=null;}
        gameFrames=0; // gameplay begins after variable-duration LAN + GL loading
        gameRenderer=view;
        gameRenderer.onReturnMain(this::returnToMenu);
        gameRenderer.clientSettings(settings);
        gameRenderer.audioBus(audio);
        gameRenderer.create();
        Gdx.input.setInputProcessor(gameRenderer.worldInputProcessor());
        Gdx.input.setCursorCatched(false);
    }
    /** Returning from live play destroys that session, not the launcher. */
    private void returnToMenu(){
        if(gameRenderer!=null){gameRenderer.dispose();gameRenderer=null;}
        readyGame=null;
        if(audio!=null)audio.menu();
        skin=new PsxHorrorMenu(true);
        ui=new SpriteBatch();
        backdrop=GpuKenneyPreview.menuBackdrop(20261020);
        backdrop.clientSettings(settings);
        backdrop.create();
        Gdx.input.setCursorCatched(false);
        Gdx.input.setInputProcessor(typing);
        gotoScreen(Screen.HOME);
        note("Returned to menu. Host and character simulation closed.");
    }
    private void changeView(int step){
        settings.distance=Math.max(45,Math.min(240,settings.distance+step));
        backdrop.clientSettings(settings);rebuild(false);
    }
    private void changeFov(int step){
        settings.fieldOfView=Math.max(55,Math.min(100,settings.fieldOfView+step));
        backdrop.clientSettings(settings);rebuild(false);
    }
    private void changeLights(int step){
        settings.lights=Math.max(0,Math.min(8,settings.lights+step));
        backdrop.clientSettings(settings);rebuild(false);
    }
    private void changeWindow(int step){
        settings.windowSize=Math.floorMod(settings.windowSize+step,
            GpuClientSettings.WINDOWS.length);
        settings.fullscreen=false;applyVideo();rebuild(false);
    }
    private void toggleFullscreen(){settings.fullscreen=!settings.fullscreen;applyVideo();rebuild(false);}
    private void toggleVsync(){settings.vsync=!settings.vsync;applyVideo();rebuild(false);}
    private void applyVideo(){
        Gdx.graphics.setVSync(settings.vsync);
        if(settings.fullscreen)Gdx.graphics.setFullscreenMode(Gdx.graphics.getDisplayMode());
        else{
            int[] size=GpuClientSettings.WINDOWS[settings.windowSize];
            Gdx.graphics.setWindowedMode(size[0],size[1]);
        }
    }
    private void cycleEnemy(int direction){
        List<String> options=List.of("low","normal","high");
        enemy=options.get(Math.floorMod(options.indexOf(enemy)+direction,options.size()));
        rebuild(false);
    }
    private void cycleLoot(int direction){
        List<String> options=List.of("scarce","normal","abundant");
        loot=options.get(Math.floorMod(options.indexOf(loot)+direction,options.size()));
        rebuild(false);
    }
    private void stepAi(int direction){ai=Math.max(0,Math.min(24,ai+direction));rebuild(false);}
    private void stepCap(int direction){capacity=Math.max(2,Math.min(32,capacity+direction));rebuild(false);}
    private void sound(String key,int direction){
        int value=switch(key){
            case "master"->settings.master;case "music"->settings.music;
            case "effects"->settings.effects;case "ambience"->settings.ambience;
            case "ui"->settings.ui;case "voice"->settings.voice;
            default->throw new IllegalArgumentException(key);
        };
        value=Math.max(0,Math.min(100,value+direction));
        switch(key){
            case "master"->settings.master=value;case "music"->settings.music=value;
            case "effects"->settings.effects=value;case "ambience"->settings.ambience=value;
            case "ui"->settings.ui=value;case "voice"->settings.voice=value;
        }
        if(audio!=null)audio.apply(settings);
        rebuild(false);
    }
    private void saveSettings(){
        try{
            settings.save();
            note("Client options saved locally.");
            gotoScreen(backFromOptions);
        }catch(IOException|IllegalArgumentException invalid){
            note("Cannot save options: "+invalid.getMessage());
        }
    }
    private void back(){
        switch(screen){
            case HOME -> {}
            case WORLDS,JOIN,CREDITS -> gotoScreen(Screen.HOME);
            case CREATE,LOAD -> gotoScreen(Screen.WORLDS);
            case FACTION -> gotoScreen(mode.equals("join")?Screen.JOIN:Screen.WORLDS);
            case CLASS -> gotoScreen(Screen.FACTION);
            case AUDIO,CONTROLS -> gotoScreen(Screen.VIDEO);
            case VIDEO -> saveSettings();
            case CONNECTING -> cancelConnection();
        }
    }
    private void activate(int direction){
        if(entries.isEmpty())return;
        if(audio!=null)audio.click();
        Entry entry=entries.get(selected);
        if(direction<0&&entry.previous()!=null)entry.previous().run();
        else if(direction>0&&entry.next()!=null)entry.next().run();
        else entry.action().run();
    }
    private void input(){
        if(Gdx.input.isKeyJustPressed(Input.Keys.ESCAPE)){back();return;}
        int formerlySelected=selected;
        if(Gdx.input.isKeyJustPressed(Input.Keys.UP))
            selected=Math.floorMod(selected-1,Math.max(1,entries.size()));
        if(Gdx.input.isKeyJustPressed(Input.Keys.DOWN)||
            Gdx.input.isKeyJustPressed(Input.Keys.TAB))
            selected=Math.floorMod(selected+1,Math.max(1,entries.size()));
        if(selected!=formerlySelected){
            replaceFieldOnType=true;
            if(audio!=null)audio.navigate();
        }
        if(Gdx.input.isKeyJustPressed(Input.Keys.LEFT))activate(-1);
        else if(Gdx.input.isKeyJustPressed(Input.Keys.RIGHT))activate(1);
        else if(Gdx.input.isKeyJustPressed(Input.Keys.ENTER))activate(0);
        else if(Gdx.input.justTouched()){
            float px=GpuScreenLayout.pointerX(Gdx.input.getX(),
                Gdx.graphics.getWidth(),backdrop.frameWidth());
            float py=GpuScreenLayout.pointerY(Gdx.input.getY(),
                Gdx.graphics.getHeight());
            for(int i=0;i<entries.size();i++){
                if(GpuScreenLayout.leftMenuHit(px,py,i,START_Y,ROW)){
                    if(selected!=i)replaceFieldOnType=true;
                    selected=i;activate(0);break;
                }
            }
        }
    }
    private void draw(){
        ui.setProjectionMatrix(new Matrix4().setToOrtho2D(0,0,backdrop.frameWidth(),H));
        ui.begin();
        skin.frame(ui,16,21,424,360);
        skin.band(ui,27,332,400,35);
        skin.font().draw(ui,"THE MALEFIC VEIL",38,355);
        skin.font().draw(ui,switch(screen){
            case HOME -> "THE CITY IS WATCHING";
            case WORLDS -> mode.equals("multi")?"HOST A WORLD":"WORLD SELECTION";
            case CREATE -> "WORLD RULES / PERSISTENT";
            case LOAD -> "SAVED WORLDS";
            case JOIN -> "JOIN LAN GAME";
            case FACTION -> "FACTION";
            case CLASS -> faction.display.toUpperCase(Locale.ROOT)+" / CLASS";
            case VIDEO -> "OPTIONS / VIDEO";
            case AUDIO -> "OPTIONS / SOUND";
            case CONTROLS -> "OPTIONS / CONTROLS";
            case CREDITS -> "CREDITS";
            case CONNECTING -> "WORLD LOADING";
        },38,341);
        // The new original art atlas is part of the *actual* native launcher,
        // not an inert design mockup. Menu labels and hitboxes stay unchanged.
        int menuIcon=switch(screen){
            case HOME -> 0;
            case WORLDS,CREATE,LOAD -> 7;
            case JOIN -> 4;
            case FACTION,CLASS -> 3;
            case VIDEO,AUDIO,CONTROLS -> 0;
            case CREDITS -> 1;
            case CONNECTING -> 2;
        };
        skin.originalMenuIcon(ui,menuIcon,399,338,23);
        if(screen==Screen.WORLDS||screen==Screen.CREATE||screen==Screen.LOAD)
            skin.originalFolderIcon(ui,screen==Screen.LOAD?3:0,371,339,22);
        for(int i=0;i<entries.size();i++){
            String label=entries.get(i).label();
            String iconGroup=null;
            int iconIndex=0;
            if(screen==Screen.LOAD&&i<Math.min(9,saves.size()-loadOffset)){
                iconGroup="files";iconIndex=1; // saved world
            }else if(screen==Screen.WORLDS&&i<2){
                iconGroup=i==0?"folders":"files";
                iconIndex=i==0?7:1;
            }else if(screen==Screen.HOME&&i<4){
                iconGroup="folders";
                iconIndex=switch(i){case 0->7;case 1,2->5;default->4;};
            }else if(screen==Screen.HOME&&i==4){
                iconGroup="actions";iconIndex=6;
            }else if(screen==Screen.CREATE&&i==0){
                iconGroup="files";iconIndex=0;
            }
            int max=iconGroup==null?49:45;
            if(label.length()>max)label=label.substring(0,max-1)+"~";
            if(iconGroup==null)
                skin.choice(ui,label,35,START_Y-i*ROW,390,22,selected==i);
            else
                skin.choiceWithFileIcon(ui,label,35,START_Y-i*ROW,390,22,
                    selected==i,iconGroup,iconIndex);
        }
        // Rotating display of a real model; not a shop or placeholder button.
        if(screen==Screen.HOME&&modelPortraits!=null){
            ArsenalCatalog.Weapon featured=ArsenalCatalog.WEAPONS[
                (int)((menuTicks/180)%ArsenalCatalog.WEAPONS.length)];
            if(modelPortraits.contains(featured.id())){
                skin.panel(ui,446,90,180,274);
                skin.band(ui,452,330,168,27);
                skin.font().draw(ui,"ARSENAL / MODEL",460,348);
                modelPortraits.draw(ui,featured.id(),462,172,150);
                skin.font().draw(ui,featured.name().toUpperCase(Locale.ROOT),461,155);
                String owner=featured.faction()<0?"FIELD LOOT":
                    ArsenalCatalog.FACTIONS[featured.faction()].toUpperCase(Locale.ROOT);
                skin.font().draw(ui,owner,461,137);
                skin.font().draw(ui,(featured.index()+1)+"/32  SOURCE GLB",461,116);
            }
        }
        skin.band(ui,17,22,422,29);
        String foot=message.length()>57?message.substring(0,55)+"~":message;
        skin.font().draw(ui,foot,32,43);
        skin.font().draw(ui,"ARROWS/TAB   ENTER   ESC BACK   CLICK/TYPE",32,29);
        if(screen==Screen.CREDITS){
            skin.font().draw(ui,"HEYHEYTHERE  /  CC BY 4.0",454,80);
        }
        ui.end();
    }
    @Override public void resize(int width,int height){
        // Subrenderers are manually created and do not receive libGDX resize
        // events automatically; propagate to both launcher and live world.
        if(backdrop!=null)backdrop.resize(width,height);
        if(gameRenderer!=null)gameRenderer.resize(width,height);
    }
    private void capture(String basename){
        // glReadPixels starts at the bottom row; PNG images start at the top.
        // Capture the *presented* window, not an offscreen approximation, and
        // orient the saved evidence exactly as the user sees the desktop.
        int width=Gdx.graphics.getBackBufferWidth();
        int height=Gdx.graphics.getBackBufferHeight();
        Pixmap pixels=Pixmap.createFromFrameBuffer(0,0,width,height);
        Pixmap upright=new Pixmap(width,height,Pixmap.Format.RGBA8888);
        try{
            for(int row=0;row<height;row++)for(int col=0;col<width;col++)
                upright.drawPixel(col,height-1-row,pixels.getPixel(col,row));
            var out=Gdx.files.absolute(new java.io.File(
                "build/test-visuals/"+basename+".png").getAbsolutePath());
            out.parent().mkdirs();
            PixmapIO.writePNG(out,upright);
        }finally{
            upright.dispose();
            pixels.dispose();
        }
    }
    private void verifyHarrowerFlow(){
        gameFrames++;
        MaleficVeil.GpuFrame frame=readyGame.gpuFrame();
        if(gameFrames==45){
            if(frame==null||!frame.connected()||!"F  SKITTER  READY".equals(frame.primaryAbility()))
                throw new IllegalStateException("Normal game did not receive the selected Harrower role");
            skitterStartX=frame.x();skitterStartZ=frame.z();
            readyGame.gpuKey(java.awt.event.KeyEvent.VK_F,true);
            readyGame.gpuKey(java.awt.event.KeyEvent.VK_F,false);
        }
        if(gameFrames>45&&frame!=null&&frame.notice().equals("SKITTER")){
            double distance=Math.hypot(frame.x()-skitterStartX,frame.z()-skitterStartZ);
            if(distance<=0||distance>3.001||!frame.primaryAbility().matches("F  SKITTER  [0-9]+s"))
                throw new IllegalStateException("Host Skitter did not apply the resolved pose and cooldown");
            capture("gpu-frontend-live-harrower");
            System.out.printf(Locale.ROOT,
                "PASS GPU_HARROWER_FRONTEND_FLOW faction=%s distance=%.3f ability=%s%n",
                faction,distance,frame.primaryAbility());
            Gdx.app.exit();
        }
        if(gameFrames>=225)throw new IllegalStateException("Timed out waiting for host Skitter");
    }

    @Override public void render(){
        if(gameRenderer!=null){
            gameRenderer.render();
            if(smoke){
                gameRenderer.assertScreenOrientation();
                capture("gpu-frontend-live-editor");
                System.out.println("PASS GPU_FRONTEND_EDITOR_VIEWPORT seed="+chosenWorld.seed());
                Gdx.app.exit();
                return;
            }
            if(harrowerFlow){
                verifyHarrowerFlow();
                return;
            }
            if(flowSmoke){
                gameFrames++;
                if(gameFrames==65)gameRenderer.auditPause(true);
                if(gameFrames==68){
                    gameRenderer.assertScreenOrientation();
                    capture("gpu-frontend-live-pause");
                }
                if(gameFrames==70)gameRenderer.auditPanel("craft");
                if(gameFrames==73)capture("gpu-frontend-live-crafting");
                if(gameFrames==76)gameRenderer.auditPanel("crew");
                if(gameFrames==79)capture("gpu-frontend-live-crew");
                if(gameFrames==82)gameRenderer.auditPanel("crew-input");
                if(gameFrames==85)capture("gpu-frontend-live-crew-input");
                if(gameFrames==88)gameRenderer.auditPanel("book");
                if(gameFrames==91)capture("gpu-frontend-live-recipe-book");
                if(gameFrames==94)gameRenderer.auditPanel("book-industrial");
                if(gameFrames==97)capture("gpu-frontend-live-industrial-book");
                if(gameFrames==100)gameRenderer.auditPanel("book-item");
                if(gameFrames==103)capture("gpu-frontend-live-item-index");
                if(gameFrames==106)gameRenderer.auditPanel("book-penitent");
                if(gameFrames==109)capture("gpu-frontend-live-penitent-book");
                if(gameFrames==112)gameRenderer.auditPanel("book-begotten");
                if(gameFrames==115)capture("gpu-frontend-live-begotten-book");
                if(gameFrames==117)gameRenderer.auditPause(false);
            }
            if(flowSmoke&&gameFrames==122){
                MaleficVeil.GpuFrame frame=readyGame.gpuFrame();
                if(frame==null||!frame.connected())
                    throw new IllegalStateException("In-window world launch not connected");
                capture("gpu-frontend-live-world");
                System.out.println("PASS GPU_UNIFIED_FRONTEND_FULL_FLOW seed="+
                    readyGame.gpuWorld().seed+" world="+readyGame.gpuFrame().connected()+
                    " faction="+faction+" role=WARDEN source=authoritative-lan");
                Gdx.app.exit();
            }
            return;
        }
        if(ready!=null){
            MaleficVeil session=ready;ready=null;
            if(screen!=Screen.CONNECTING||readyAttempt!=connectionAttempt.get()){
                session.gpuShutdown();
            }else{
            readyGame=session;
            switchView(new GpuKenneyPreview(session,false));
            System.out.println("PASS GPU_UNIFIED_FRONTEND_SESSION seed="+session.gpuWorld().seed);
            gameRenderer.render();return;
            }
        }
        if(failed!=null){
            Throwable why=failed;failed=null;
            if(screen==Screen.CONNECTING&&failedAttempt==connectionAttempt.get()){
                gotoScreen(Screen.CLASS);
                Throwable root=why;
                while(root.getCause()!=null&&(root instanceof java.lang.reflect.InvocationTargetException||
                    root instanceof RuntimeException))root=root.getCause();
                if(harrowerFlow)throw new IllegalStateException("Could not start Harrower smoke",root);
                note(root instanceof MaleficVeil.RoleLaunchException?root.getMessage():
                    "Cannot join/start world (NET-04). No insecure fallback.");
            }
        }
        if(smoke&&frames==65)activate(0);
        else input();
        // A menu action can install the editor and dispose the backdrop this frame.
        if(gameRenderer!=null)return;
        menuTicks++;
        // Both UI art and licensed GLBs enter the same FBO before screen
        // presentation. Do not draw an extra, reversed default-FBO overlay.
        backdrop.launcherOverlay(this::draw);
        backdrop.render();
        if(flowSmoke){
            frames++;
            if(frames==18){
                if(screen!=Screen.HOME)throw new IllegalStateException("Wrong launcher home state");
                selected=0;activate(0);
                if(screen!=Screen.WORLDS)throw new IllegalStateException("Solo mode button failed");
                selected=0;activate(0);
                if(screen!=Screen.CREATE)throw new IllegalStateException("Create button failed");
                // Drive the same in-window text field events users type, rather
                // than assign test-only values behind the menu's back.
                selected=0;replaceFieldOnType=true;
                String generatedName="UIFlow"+Long.toUnsignedString(System.nanoTime(),36);
                for(char letter:generatedName.toCharArray())typing.keyTyped(letter);
                if(!worldName.equals(generatedName))
                    throw new IllegalStateException("Real world name text editing failed");
                selected=1;replaceFieldOnType=true;
                for(char letter:"20261020".toCharArray())typing.keyTyped(letter);
                if(!seedText.equals("20261020"))
                    throw new IllegalStateException("Real world seed text editing failed");
                selected=entries.size()-2;activate(0);
                if(screen!=Screen.FACTION)throw new IllegalStateException(
                    "Persistent world creation button failed");
                selected=harrowerFlow?CharacterRoster.Faction.THE_BEGOTTEN.ordinal():0;
                activate(0);
                if(screen!=Screen.CLASS)throw new IllegalStateException("Faction button failed");
                selected=0;activate(0);
                if(screen!=Screen.CONNECTING)throw new IllegalStateException("Class selection button failed");
            }
        }
        if(smoke){
            frames++;
            switch(frames){
                case 10 -> {
                    backdrop.assertScreenOrientation();
                    if(backdrop.frameWidth()!=GpuScreenLayout.width(
                        Gdx.graphics.getWidth(),Gdx.graphics.getHeight()))
                        throw new IllegalStateException("Incorrect widescreen launcher viewport");
                    capture("gpu-frontend-home");
                }
                case 14 -> Gdx.graphics.setWindowedMode(1000,420);
                case 19 -> {
                    int expected=GpuScreenLayout.width(1000,420);
                    if(backdrop.frameWidth()!=expected)
                        throw new IllegalStateException("Widescreen resize lost: "+
                            backdrop.frameWidth()+" expected="+expected);
                    backdrop.assertScreenOrientation();
                    System.out.println("PASS GPU_ULTRAWIDE_MENU_LAYOUT frame="+
                        expected+"x400 panel=left");
                }
                case 20 -> gotoScreen(Screen.VIDEO);
                case 24 -> capture("gpu-frontend-video");
                case 26 -> Gdx.graphics.setWindowedMode(1280,720);
                case 28 -> gotoScreen(Screen.AUDIO);
                case 32 -> capture("gpu-frontend-audio");
                case 36 -> gotoScreen(Screen.CONTROLS);
                case 40 -> capture("gpu-frontend-controls");
                case 43 -> {worldMode("solo");gotoScreen(Screen.CREATE);}
                case 48 -> capture("gpu-frontend-create-world");
                case 50 -> {mode="join";gotoScreen(Screen.JOIN);}
                case 54 -> {
                    capture("gpu-frontend-join");
                    portText="NOT_A_PORT";selected=2;activate(0);
                    if(screen!=Screen.JOIN)
                        throw new IllegalStateException("Invalid LAN port allowed connection");
                    portText="7777";
                    System.out.println("PASS GPU_FRONTEND_INVALID_JOIN_REJECTED");
                }
                case 58 -> gotoScreen(Screen.CONNECTING);
                case 62 -> {
                    if(screen!=Screen.CONNECTING)
                        throw new IllegalStateException("Expected left anchored loading menu");
                    capture("gpu-frontend-loading-left");
                    System.out.println("PASS GPU_LEFT_LOADING_MENU frame="+
                        backdrop.frameWidth()+"x400");
                }
                case 63 -> gotoScreen(Screen.HOME);
                case 65 -> {
                    if(skin.sourcedDraws()<150)
                        throw new IllegalStateException("Original source menu skin absent");
                    capture("gpu-unified-front-end");
                    System.out.println("PASS GPU_UNIFIED_FRONTEND_MENU camera=animated-city ui="+
                        skin.sourcedDraws()+" screens=HOME,VIDEO,AUDIO,CONTROLS,CREATE,JOIN"+
                        " resolution="+Gdx.graphics.getWidth()+"x"+Gdx.graphics.getHeight());
                    selected=3;activate(0);
                    if(screen!=Screen.WORLDS)throw new IllegalStateException("Editor world menu failed");
                    selected=0;activate(0);
                    if(screen!=Screen.CREATE)throw new IllegalStateException("Editor world creation menu failed");
                    worldName="UIEdit"+Long.toUnsignedString(System.nanoTime(),36);
                    seedText="20261020";
                    selected=entries.size()-2;
                }
                default -> {}
            }
        }
    }
    @Override public void dispose(){
        if(gameRenderer!=null)gameRenderer.dispose();
        if(backdrop!=null)backdrop.dispose();
        if(skin!=null)skin.close();
        if(modelPortraits!=null)modelPortraits.close();
        if(ui!=null)ui.dispose();
        if(audio!=null)audio.close();
    }
}
