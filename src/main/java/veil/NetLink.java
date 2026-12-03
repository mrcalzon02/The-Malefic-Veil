package veil;

import java.io.*;
import java.net.*;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
/** Thin async LAN wire client; never modifies Swing components on socket reader. */
public final class NetLink implements AutoCloseable {
    private static final int HOST_READ_TIMEOUT_MS = 10_000;
    private volatile HostDisconnect hostDisconnect;
    public static final class Remote {
        public volatile double x,y,angle,opacity;
        public volatile int hp,classId;
        public final double elevation;
        private final int level,stair;
        private final PlayerAppearance appearance;
        private final PlayerMotion motion;
        final int heldWeapon;
        Remote(double x,double y,double a,int hp,double opacity,int classId,
               double elevation,int level,int stair,PlayerAppearance appearance,PlayerMotion motion){
            this(x,y,a,hp,opacity,classId,elevation,level,stair,appearance,motion,-1);
        }
        Remote(double x,double y,double a,int hp,double opacity,int classId,
               double elevation,int level,int stair,PlayerAppearance appearance,PlayerMotion motion,
               int heldWeapon){
            this.x=x;this.y=y;this.angle=a;this.hp=hp;this.opacity=opacity;this.classId=classId;
            this.elevation=elevation;this.level=level;this.stair=stair;
            this.appearance=appearance;this.motion=motion;
            this.heldWeapon=heldWeapon;
        }
        /** Null for legacy hosts and actors without a negotiated appearance. */
        public PlayerAppearance appearance(){return appearance;}
        /** Null until the host negotiates authoritative animation phase. */
        public PlayerMotion motion(){return motion;}
        public CityTraversal.Pose walkingPose(){return new CityTraversal.Pose(x,y,elevation,level,stair);}
    }
    public record Rpg(int level,long experience,long next,long aliveMs,double streakBonus,
                      int marksmanship,int athletics,int engineering,int scavenging,int survival,
                      long protectionMs,int hunger,int hydration){}
    public record NpcRank(int level,String archetype){}
    public record AiActor(String faction,int level,String group,String activity,
                          int buildings,String duty){}
    public record Self(int health,int sanity,int cash,int supplies,int medkits,
        int pistolReserve,int shellReserve,int pistolClip,int shellClip,boolean dead,int frags,
        double x,double y,double angle,double visibility,double elevation,int level,int stair){
        public CityTraversal.Pose walkingPose(){return new CityTraversal.Pose(x,y,elevation,level,stair);}
    }
    private static CityTraversal.Pose decodeWalk(String[] packet,int xIndex,int walkIndex){
        double x=Double.parseDouble(packet[xIndex]),y=Double.parseDouble(packet[xIndex+1]);
        double height=packet.length==walkIndex?0:Double.parseDouble(packet[walkIndex]);
        int level=packet.length==walkIndex?0:Integer.parseInt(packet[walkIndex+1]);
        int stair=packet.length==walkIndex?-1:Integer.parseInt(packet[walkIndex+2]);
        if(!Double.isFinite(x)||!Double.isFinite(y)||!Double.isFinite(height)||
           height<0||height>9||level<0||level>2||stair< -1||stair>=CityLayout.GRID*CityLayout.GRID*3)
            return null;
        return new CityTraversal.Pose(x,y,height,level,stair);
    }
    public record DeviceEvent(int index,int kind,double x,double y,int hp){}
    public record FieldEvent(int id,int blueprint,double x,double y,double height,int hp,long remaining,boolean flying){}
    public record FieldBurst(double x,double y,int faction){}
    /** Host-only NPC pose and attack intent; legacy five-field NPCs remain readable. */
    public record NpcEvent(int index,double x,double y,int hp,int attackPhase,int attackTargetId){}
    /** Complete snapshots replace older poses for the same stable slot during loading. */
    public static final class NpcSnapshots {
        private static final int MAX_SLOTS = 2048;
        private final LinkedHashMap<Integer, NpcEvent> pending = new LinkedHashMap<>();

        synchronized void add(NpcEvent event) {
            if (event.index() >= 0 && event.index() < MAX_SLOTS) pending.put(event.index(), event);
        }

        synchronized List<NpcEvent> drain() {
            if (pending.isEmpty()) return List.of();
            var snapshots = List.copyOf(pending.values());
            pending.clear();
            return snapshots;
        }

        public synchronized void clear() { pending.clear(); }
        public synchronized int size() { return pending.size(); }
    }
    static NpcEvent decodeNpc(String[] fields){
        if(fields.length!=5&&fields.length!=7)return null;
        int phase=fields.length==7?Integer.parseInt(fields[5]):0;
        int target=fields.length==7?Integer.parseInt(fields[6]):-1;
        if(phase<LostBoneShiv.IDLE||phase>LostBoneShiv.RECOVERY)return null;
        return new NpcEvent(Integer.parseInt(fields[1]),
            Double.parseDouble(fields[2]),Double.parseDouble(fields[3]),
            Integer.parseInt(fields[4]),phase,target);
    }
    public record ShotEvent(long sequence,boolean fired,String outcome,int targetId,int damage,int ammo){}
    public record BuildEvent(int kind,String reason,int cashCost,int suppliesCost){}
    public record Car(int id,double x,double y,double heading,double speed,double fuel,int hp,int driverId){}
    public record CargoYard(int id,int x,int y,String type,int stock){}
    public record CargoDrop(int id,double x,double y,String type){}
    public record CargoLaydownResult(boolean stored,int loads){}
    public record CargoLaydownWithdrawal(ArenaSystems.LaydownWithdrawalStatus status,
                                         SurvivalCrafting.Item item,int loads){}
    public record ResourceNode(int id,double x,double y,String type,int remaining,int capacity){}
    public record SalvageNode(int id,String source,double x,double y,boolean depleted){}
    public record LooseItem(long id,double x,double y,String item,int quantity,long expiry){}
    public record WeatherSnapshot(String preset,double dayFraction){}


    // Core session state from the original LAN transport. Preserve it when
    // extending ordinary world-resource replication; NEVER replace it.
    private final Socket socket;
    private final PrintWriter writer;
    public final long seed;
    public final CityLayout.Version cityVersion;
    private final HostCitySceneSelection cityScene;
    private final World verifiedCityWorld;
    public final int id;
    public final ConcurrentHashMap<Integer,Remote> others=new ConcurrentHashMap<>();
    public final ConcurrentHashMap<Integer,Car> cars=new ConcurrentHashMap<>();
    private volatile java.util.List<GpuMachineWire.Operating> operatingMachines=java.util.List.of();
    public java.util.List<GpuMachineWire.Operating> operatingMachines(){return operatingMachines;}

    public final ConcurrentHashMap<Integer,NpcRank> npcRanks=new ConcurrentHashMap<>();
    public final ConcurrentHashMap<Integer,AiActor> aiActors=new ConcurrentHashMap<>();
    public final ConcurrentHashMap<String,Integer> survivalInventory=new ConcurrentHashMap<>();

    public final ConcurrentHashMap<Integer,ResourceNode> resourceNodes=new ConcurrentHashMap<>();
    public final ConcurrentLinkedQueue<String> harvestResults=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    public final ConcurrentHashMap<Integer,SalvageNode> salvageNodes=new ConcurrentHashMap<>();
    public final ConcurrentHashMap<Long,LooseItem> looseItems=new ConcurrentHashMap<>();
    public final ConcurrentLinkedQueue<String> itemResults=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    public final ConcurrentLinkedQueue<String> arsenalResults=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    public final ConcurrentLinkedQueue<Integer> arsenalPicked=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    public final ConcurrentHashMap<Integer,Integer> benchTiers=new ConcurrentHashMap<>();
    private volatile ArsenalSystems.View arsenalView;
    private volatile java.util.List<ArsenalSystems.Effect> arsenalEffects=java.util.List.of();
    public ArsenalSystems.View arsenal(){return arsenalView;}
    public java.util.List<ArsenalSystems.Effect> arsenalEffects(){return arsenalEffects;}
    private volatile WeatherSnapshot authoritativeWeather;
    public WeatherSnapshot weather(){return authoritativeWeather;}
    private final HostWaterWire.Receiver waterReceiver;
    private volatile dev.mrcalzon.water.WaterDocument authoritativeWater;
    /** Verified host snapshot; never constructed from client editor state. */
    public dev.mrcalzon.water.WaterDocument authoredWater(){return authoritativeWater;}
    private volatile Rpg rpg;
    private volatile boolean hardcore;
    private volatile String faction="NONE",crew="NONE",crewRole="NONE";
    public Rpg rpg(){return rpg;}
    public boolean hardcore(){return hardcore;}
    public String faction(){return faction;}
    public String crew(){return crew;}
    public String crewRole(){return crewRole;}

    public final ConcurrentHashMap<Integer,String> truckCargo=new ConcurrentHashMap<>();
    public final ConcurrentHashMap<Integer,CargoYard> cargoYards=new ConcurrentHashMap<>();
    public final ConcurrentHashMap<Integer,CargoDrop> cargoDrops=new ConcurrentHashMap<>();
    public final ConcurrentLinkedQueue<String> cargoResults=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    public final ConcurrentLinkedQueue<CargoLaydownResult> cargoLaydownResults=
        new hbnet.BoundedEventQueue<>(32,this::overflow);
    public final ConcurrentLinkedQueue<ArenaSystems.FreightBayDeliveryStatus> freightBayResults=
        new hbnet.BoundedEventQueue<>(32,this::overflow);
    public final ConcurrentLinkedQueue<CargoLaydownWithdrawal> cargoLaydownWithdrawals=
        new hbnet.BoundedEventQueue<>(32,this::overflow);
    public final ConcurrentHashMap<String,Integer> campStock=new ConcurrentHashMap<>();
    public final ConcurrentLinkedQueue<String> campStockResults=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    public final ConcurrentLinkedQueue<String> factoryResults=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    public final ConcurrentLinkedQueue<String> factionResults=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    public final ConcurrentLinkedQueue<String> craftResults=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    public final ConcurrentLinkedQueue<String> consumeResults=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    public final ConcurrentLinkedQueue<String> rideResults=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    public final ConcurrentLinkedQueue<Integer> pickedUp=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    public final ConcurrentLinkedQueue<DeviceEvent> structures=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    public final ConcurrentHashMap<Integer,FieldEvent> activeFields=new ConcurrentHashMap<>();
    public final ConcurrentLinkedQueue<FieldBurst> fieldBursts=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    public final ConcurrentLinkedQueue<String> fieldResults=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    public final NpcSnapshots npcs = new NpcSnapshots();
    public final ConcurrentLinkedQueue<ShotEvent> shots=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    public final ConcurrentLinkedQueue<BuildEvent> buildResults=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    private final AtomicLong shotIds=new AtomicLong();
    private volatile Self self;
    private volatile String accountKey;
    private volatile boolean connected=true;
    private volatile boolean cityFloors,actorStyle,actorMotion,actorRole;
    private volatile boolean actorEquipment;
    private volatile boolean fearScentSupported;
    private volatile boolean listeningHorrorSupported;
    private final AtomicLong listeningHorrorRequests = new AtomicLong();
    private volatile long listeningSequence, listeningActiveUntil, listeningCooldownUntil;
    private long lastListeningResult;
    private final AtomicReference<ListeningHorror.Status> listeningDenial = new AtomicReference<>();
    private record ListeningPulse(long sequence, int directions, long expiresAt) {}
    private volatile ListeningPulse listeningPulse;
    private record FearScentReceipt(FearScent direction, long receivedAt) {}
    private volatile FearScentReceipt fearScentReceipt;
    private static final long MAX_SKITTER_COOLDOWN_MS=20_000;
    private volatile String selectedRoleId;
    private final AtomicLong skitterIds=new AtomicLong();
    private long lastSkitterReceipt;
    private record SkitterCooldown(long durationMs,long receivedAt) {}
    private volatile SkitterCooldown skitterCooldown=new SkitterCooldown(0,System.nanoTime());

    public record RoleResult(String roleId,boolean accepted) {}
    public enum SkitterStatus { OK, ROLE_REQUIRED, NOT_READY, NOT_GROUNDED, COOLDOWN, BLOCKED }
    public record SkitterResult(long sequence,SkitterStatus status,CityTraversal.Pose pose,long cooldownMs) {
        public boolean activated(){return status==SkitterStatus.OK;}
    }
    public final ConcurrentLinkedQueue<RoleResult> roleResults=new hbnet.BoundedEventQueue<>(64,this::overflow);
    public final ConcurrentLinkedQueue<SkitterResult> skitterResults=new hbnet.BoundedEventQueue<>(64,this::overflow);
    public boolean cityFloors(){return cityFloors;}
    public boolean actorStyle(){return actorStyle;}
    public boolean actorMotion(){return actorMotion;}
    public boolean actorRole(){return actorRole;}
    public boolean listeningHorrorSupported() { return listeningHorrorSupported; }
    public long listeningHorrorCooldownMs() { return remainingMs(listeningCooldownUntil); }
    public long listeningHorrorActiveMs() { return remainingMs(listeningActiveUntil); }
    ListeningHorror.Status takeListeningHorrorDenial() { return listeningDenial.getAndSet(null); }
    public int listeningHorrorDirections() {
        var current = self;
        var pulse = listeningPulse;
        return connected && current != null && !current.dead() && current.stair() < 0
            && PlayerAppearance.isHarrower(selectedRoleId) && pulse != null && pulse.sequence() == listeningSequence
            && System.nanoTime() < pulse.expiresAt() && listeningHorrorActiveMs() > 0 ? pulse.directions() : 0;
    }

    private static long remainingMs(long deadline) {
        return deadline == 0 ? 0 : Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
    }
    public boolean fearScentSupported() { return fearScentSupported; }
    public FearScent fearScent() {
        var receipt = fearScentReceipt;
        var current = self;
        if (!connected || current == null || current.dead() || current.stair() >= 0
            || !PlayerAppearance.isHarrower(selectedRoleId)
            || receipt == null || System.nanoTime() - receipt.receivedAt() >=
                TimeUnit.MILLISECONDS.toNanos(FearScent.EXPIRES_MS)) return null;
        return receipt.direction();
    }
    public String selectedRoleId(){return selectedRoleId;}
    public long skitterCooldownMs(){
        var receipt=skitterCooldown;
        long elapsed=TimeUnit.NANOSECONDS.toMillis(Math.max(0,System.nanoTime()-receipt.receivedAt()));
        return Math.max(0,receipt.durationMs()-elapsed);
    }
    private volatile long roundTripMs=-1;
    private final AtomicLong pingIds=new AtomicLong();
    private volatile long waitingPing=-1,pingSentNanos=0;
    private volatile int[] spawnScores={0,0,0};
    private volatile long respawnRemainingMs=0;
    private volatile long respawnTimerReceivedAt=System.nanoTime();
    public long respawnRemainingMs(){
        long elapsed=TimeUnit.NANOSECONDS.toMillis(Math.max(0,System.nanoTime()-respawnTimerReceivedAt));
        return Math.max(0,respawnRemainingMs-elapsed);
    }
    public final ConcurrentLinkedQueue<String> respawnResults=new hbnet.BoundedEventQueue<>(2048,this::overflow);
    /** Authenticated, authoritative inspection for one nearby owned factory. */
    public volatile ArenaSystems.FactoryInspection factoryInspection;
    public volatile ArenaSystems.ConveyorInspection conveyorInspection;
    public volatile ArenaSystems.ProductionOverview productionOverview;
    private record Greeting(BufferedReader reader,PrintWriter writer,int id,long seed,
                            CityLayout.Version cityVersion,HostCitySceneSelection cityScene,World verifiedWorld){}
    private static Greeting greet(Socket socket,String host,int port,boolean legacy,java.util.UUID localWorld)
            throws IOException{
        try{
            socket.setSoTimeout(4000);
            BufferedReader reader=new BufferedReader(new InputStreamReader(socket.getInputStream()));
            PrintWriter writer=new PrintWriter(new OutputStreamWriter(socket.getOutputStream()),true);
            String hello=hbnet.Lines.read(reader,CitySceneWire.MAX_FRAME);
            HostCitySceneSelection scene=null;
            World verifiedWorld=null;
            if(CitySceneWire.isOffer(hello)){
                scene=CitySceneWire.read(hello);
                var manifest=scene.manifest();
                if(localWorld!=null&&!localWorld.equals(manifest.worldId()))throw hbnet.Hbnet.failure();
                verifiedWorld=scene.resolve(manifest.worldId(),new World(manifest.seed(),manifest.layout()));
                writer.println(CitySceneWire.ack(scene.revision()));
                if(writer.checkError())throw hbnet.Hbnet.failure();
                hello=hbnet.Lines.read(reader,CitySceneWire.MAX_FRAME);
            }
            String[] parts=hello==null?new String[0]:hello.split("\\|",-1);
            if(parts.length<4||!parts[0].equals("WELCOME"))throw hbnet.Hbnet.failure();
            int id=Integer.parseInt(parts[1]);long seed=Long.parseLong(parts[2]);
            if(id<1)throw hbnet.Hbnet.failure();
            CityLayout.Version layout;
            if(scene!=null&&parts.length==6&&parts[3].equals("5")){
                layout=CityLayout.Version.fromId(Integer.parseInt(parts[4]));
                if(!scene.revision().equals(parts[5])||scene.manifest().seed()!=seed||scene.manifest().layout()!=layout)
                    throw hbnet.Hbnet.failure();
            }else if(scene==null&&parts.length==4&&parts[3].equals("3")){
                layout=CityLayout.Version.LEGACY;
            }else if(scene==null&&parts.length==5&&parts[3].equals("4")){
                layout=CityLayout.Version.fromId(Integer.parseInt(parts[4]));
            }else throw hbnet.Hbnet.failure();
            if(legacy)writer.println("AUTH|"+(localWorld==null?
                PlayerIdentity.forServer(host,port):PlayerIdentity.forLocalWorld(localWorld)));
            if(writer.checkError())throw hbnet.Hbnet.failure();
            socket.setSoTimeout(HOST_READ_TIMEOUT_MS);
            return new Greeting(reader,writer,id,seed,layout,scene,verifiedWorld);
        }catch(IOException|RuntimeException failed){try{socket.close();}catch(IOException ignored){}throw hbnet.Hbnet.failure();}
    }
    private void overflow(){connected=false;try{if(socket!=null)socket.close();}catch(IOException ignored){}}
    public NetLink(String host,int port)throws IOException {
        this(host,port,null);
    }
    public NetLink(String host,int port,hbnet.Hbnet.Client transport)throws IOException {
        this(host,port,transport,null);
    }

    /** A solo world keeps its local account even when the temporary listener port changes. */
    public static NetLink localWorld(int port,java.util.UUID worldId)throws IOException {
        return new NetLink("127.0.0.1",port,null,java.util.Objects.requireNonNull(worldId,"solo world ID"));
    }

    private NetLink(String host,int port,hbnet.Hbnet.Client transport,java.util.UUID localWorld)throws IOException {
        socket=transport==null?new Socket():transport.connect(host,port);
        if(transport==null)try{socket.connect(new InetSocketAddress(hbnet.Hbnet.lanAddress(host),port),4000);}catch(IOException|RuntimeException failed){try{socket.close();}catch(IOException ignored){}throw hbnet.Hbnet.failure();}
        Greeting greeting=greet(socket,host,port,transport==null,localWorld);
        BufferedReader reader=greeting.reader();writer=greeting.writer();id=greeting.id();seed=greeting.seed();cityVersion=greeting.cityVersion();
        cityScene=greeting.cityScene();
        verifiedCityWorld=greeting.verifiedWorld();
        waterReceiver=new HostWaterWire.Receiver(seed);
        send("CITY_FLOORS|1");
        send("ACTOR_STYLE|1");
        send("ACTOR_MOTION|1");
        send("ACTOR_ROLE|1");
        send("ACTOR_EQUIPMENT|1");
        send("FEAR_SCENT_CAP|1");
        send("LISTEN_HORROR_CAP|1");
        Thread t=new Thread(()->{
            String line;
            try{
                while((line=hbnet.Lines.read(reader,16384))!=null){
                    String[] s=line.split("\\|");
                    try{
                        switch(s[0]){
                            case "WATER_BEGIN", "WATER_BODY", "WATER_END" -> {
                                var full=waterReceiver.accept(line);
                                if(full!=null)authoritativeWater=full;
                            }
                            case "CITY_FLOORS" -> {
                                if(s.length==2&&s[1].equals("1"))cityFloors=true;
                            }
                            case "ACTOR_STYLE" -> {
                                if(cityFloors&&line.equals("ACTOR_STYLE|1"))actorStyle=true;
                            }
                            case "ACTOR_MOTION" -> {
                                if(actorStyle&&line.equals("ACTOR_MOTION|1"))actorMotion=true;
                            }
                            case "ACTOR_ROLE" -> {
                                if(actorMotion&&line.equals("ACTOR_ROLE|1"))actorRole=true;
                            }
                            case "ACTOR_EQUIPMENT" -> {
                                if(actorRole&&line.equals("ACTOR_EQUIPMENT|1"))actorEquipment=true;
                            }
                            case "ROLE_STATE" -> {
                                if(!actorRole||s.length!=3)continue;
                                boolean none=s[1].equals("-");
                                if(!none&&!PlayerAppearance.isHarrower(s[1]))continue;
                                long cooldown=Long.parseLong(s[2]);
                                if(cooldown<0||cooldown>MAX_SKITTER_COOLDOWN_MS||(none&&cooldown!=0))continue;
                                skitterCooldown=new SkitterCooldown(cooldown,System.nanoTime());
                                selectedRoleId=none?null:s[1];
                                if (none) fearScentReceipt = null;
                            }
                            case "ROLE_RESULT" -> {
                                if(actorRole&&s.length==3&&PlayerAppearance.isHarrower(s[1])&&
                                    (s[2].equals("OK")||s[2].equals("DENIED")))
                                    roleResults.add(new RoleResult(s[1],s[2].equals("OK")));
                            }
                            case "SKITTER_RESULT" -> {
                                if(actorRole&&s.length==9)decodeSkitterReceipt(s);
                            }
                            case "FEAR_SCENT_CAP" -> {
                                if (actorRole && line.equals("FEAR_SCENT_CAP|1")) fearScentSupported = true;
                            }
                            case "FEAR_SCENT" -> {
                                var current = self;
                                if (!fearScentSupported || !PlayerAppearance.isHarrower(selectedRoleId)
                                    || current == null || current.dead() || current.stair() >= 0
                                    || s.length != 2 || line.endsWith("|")) continue;
                                try {
                                    fearScentReceipt = s[1].equals("NONE") ? null :
                                        new FearScentReceipt(FearScent.valueOf(s[1]), System.nanoTime());
                                } catch (IllegalArgumentException invalid) {
                                    // Ignore malformed optional cues without disturbing the session.
                                }
                            }
                            case "LISTEN_HORROR_CAP" -> {
                                if (actorRole && line.equals("LISTEN_HORROR_CAP|1")) listeningHorrorSupported = true;
                            }
                            case "LISTEN_HORROR_COOLDOWN", "LISTEN_HORROR_RESULT", "LISTEN_HORROR_PULSE" -> {
                                if (listeningHorrorSupported && !line.endsWith("|")) decodeListeningHorror(s);
                            }
                            case "PEER" -> {
                                boolean equipped=s.length==17;
                                boolean animated=equipped||s.length==16;
                                boolean styled=animated||s.length==14;
                                if(!styled&&s.length!=8&&s.length!=11)continue;
                                int pid=Integer.parseInt(s[1]);
                                if(pid==id||pid==0||line.endsWith("|"))continue;
                                if(pid>0&&(styled!=actorStyle||animated!=actorMotion))continue;
                                if(pid>0&&equipped!=actorEquipment)continue;
                                if(pid<0&&styled)continue;
                                CityTraversal.Pose pose=decodeWalk(s,2,8);
                                if(pose==null)continue;
                                double angle=Double.parseDouble(s[4]),opacity=Double.parseDouble(s[6]);
                                if(!Double.isFinite(angle)||!Double.isFinite(opacity))continue;
                                int health=Integer.parseInt(s[5]),classId=Integer.parseInt(s[7]);
                                int held=equipped?Integer.parseInt(s[16]):-1;
                                if(held < -1 || held >= 32 || (health<=0&&held>=0))continue;
                                PlayerAppearance appearance=null;
                                PlayerMotion motion=null;
                                if(styled)try{
                                    appearance=PlayerAppearance.read(s[11],classId,s[12],s[13],actorRole);
                                    if(animated)motion=new PlayerMotion(PlayerMotion.Clip.valueOf(s[14]),Integer.parseInt(s[15]));
                                }catch(IllegalArgumentException invalid){continue;}
                                others.put(pid,new Remote(pose.x(),pose.y(),angle,health,
                                    ArenaSystems.opacity(opacity),classId,pose.elevation(),pose.level(),pose.stair(),
                                    appearance,motion,held));
                            }
                            case "LEFT" -> {
                                if(s.length==2){
                                    int who=Integer.parseInt(s[1]);
                                    others.remove(who);aiActors.remove(who);
                                }
                            }
                            case "AI_ACTOR" -> {
                                // AI_ACTOR|id|faction|level|group|activity|buildings|duty
                                // Keep network payload shape exactly aligned
                                // with LanServer.aiPacket, not a stale 7-field
                                // event that silently discards every AI actor.
                                if(s.length==8){
                                    int actor=Integer.parseInt(s[1]);
                                    int level=Integer.parseInt(s[3]);
                                    int bases=Integer.parseInt(s[6]);
                                    if(actor>=0||level<1||level>50||bases<0||
                                       !Set.of("BUILDER","PROVISIONER","SENTINEL")
                                           .contains(s[7]))continue;
                                    aiActors.put(actor,new AiActor(s[2],level,
                                        s[4],s[5],bases,s[7]));
                                }
                            }
                            case "ARS_STATE" -> arsenalView=ArsenalWire.state(s);
                            case "ARS_FX" -> arsenalEffects=ArsenalWire.effects(s.length==2?s[1]:"");
                            case "ARS_PICKED" -> {if(s.length==2)arsenalPicked.add(Integer.parseInt(s[1]));}
                            case "ARS_BENCH" -> {if(s.length==3)benchTiers.put(Integer.parseInt(s[1]),Integer.parseInt(s[2]));}
                            case "ARS_RESULT" -> {if(s.length==2&&arsenalResults.size()<64)arsenalResults.add(s[1]);}
                            case "ARS_SHOT" -> {if(s.length==5&&arsenalResults.size()<64)
                                arsenalResults.add(Boolean.parseBoolean(s[1])?
                                    (Integer.parseInt(s[3])>0?"HIT_"+s[3]:"FIRED"):s[2]);}
                            case "PICKUP" -> {if(s.length==2)pickedUp.add(Integer.parseInt(s[1]));}
                            case "RESOURCE_RESET" -> resourceNodes.clear();
                            case "RESOURCE_NODE" -> {
                                if(s.length==7){
                                    ResourceNode node=new ResourceNode(Integer.parseInt(s[1]),
                                        Double.parseDouble(s[2]),Double.parseDouble(s[3]),s[4],
                                        Integer.parseInt(s[5]),Integer.parseInt(s[6]));
                                    resourceNodes.put(node.id(),node);
                                }
                            }
                            case "SCAVENGE_NODE" -> {
                                if(s.length==6){
                                    int node=Integer.parseInt(s[1]);
                                    salvageNodes.put(node,new SalvageNode(node,s[2],
                                        Double.parseDouble(s[3]),Double.parseDouble(s[4]),
                                        Boolean.parseBoolean(s[5])));
                                }
                            }
                            case "SCAVENGE_TAKEN" -> {
                                if(s.length==2)salvageNodes.computeIfPresent(
                                    Integer.parseInt(s[1]),(id,n)->new SalvageNode(id,
                                        n.source(),n.x(),n.y(),true));
                            }
                            case "GROUND_ITEM" -> {
                                if(s.length==7){
                                    long id=Long.parseLong(s[1]);
                                    looseItems.put(id,new LooseItem(id,Double.parseDouble(s[2]),
                                        Double.parseDouble(s[3]),s[4],Integer.parseInt(s[5]),
                                        Long.parseLong(s[6])));
                                }
                            }
                            case "GROUND_TAKEN" -> {
                                if(s.length==2)looseItems.remove(Long.parseLong(s[1]));
                            }
                            case "SCAVENGE_RESULT", "DROP_RESULT", "GET_DROP_RESULT",
                                 "TRADE_RESULT", "TRADE_RECEIVED" -> itemResults.add(line);
                            case "HARVEST_RESULT" -> {
                                if(s.length==3)harvestResults.add(s[1]+"|"+s[2]);
                            }
                            case "FIELD" -> {
                                if(s.length==9){
                                    FieldEvent field=new FieldEvent(Integer.parseInt(s[1]),Integer.parseInt(s[2]),
                                        Double.parseDouble(s[3]),Double.parseDouble(s[4]),Double.parseDouble(s[5]),
                                        Integer.parseInt(s[6]),Long.parseLong(s[7]),s[8].equals("1"));
                                    if(field.hp()>0)activeFields.put(field.id(),field);
                                    else activeFields.remove(field.id());
                                }
                            }
                            case "FIELD_GONE" -> {
                                if(s.length==2)activeFields.remove(Integer.parseInt(s[1]));
                            }
                            case "FIELD_BURST" -> {
                                if(s.length==4)fieldBursts.add(new FieldBurst(
                                    Double.parseDouble(s[1]),Double.parseDouble(s[2]),Integer.parseInt(s[3])));
                            }
                            case "FIELD_THROW_RESULT" -> {
                                if(s.length==3)fieldResults.add(s[1]+"|"+s[2]);
                            }
                            case "MACHINE_AUDIO" -> {
                                try{operatingMachines=GpuMachineWire.decode(line);}
                                catch(IllegalArgumentException invalid){
                                    // Fail silent instead of inventing active machinery
                                    // from malformed or stale host packets.
                                    operatingMachines=java.util.List.of();
                                }
                            }
                            case "DEVICE" -> {
                                if(s.length==6)structures.add(new DeviceEvent(Integer.parseInt(s[1]),
                                    Integer.parseInt(s[2]),Double.parseDouble(s[3]),Double.parseDouble(s[4]),Integer.parseInt(s[5])));
                            }
                            case "WEATHER" -> {
                                if(s.length==3){
                                    String preset=s[1];
                                    double day=Double.parseDouble(s[2]);
                                    if(preset.matches("[A-Z_]{3,24}")&&
                                       Double.isFinite(day)&&day>=0&&day<1)
                                        authoritativeWeather=new WeatherSnapshot(preset,day);
                                }
                            }
                            case "SERVER_MODE" -> {
                                if(s.length==2)hardcore=s[1].equals("HARDCORE");
                            }
                            case "CRAFT_RESULT" -> {
                                if(s.length==3)craftResults.add(s[1]+"|"+s[2]);
                            }
                            case "CONSUME_RESULT" -> {
                                if(s.length==3)consumeResults.add(s[1]+"|"+s[2]);
                            }
                            case "FACTION_RESULT", "CREW_RESULT", "CREW_INVITE" -> {
                                factionResults.add(line);
                            }
                            case "FACTION_STATE" -> {
                                if(s.length==4){faction=s[1];crew=s[2];crewRole=s[3];}
                            }
                            case "NPC_RANK" -> {
                                if(s.length==4)npcRanks.put(Integer.parseInt(s[1]),
                                    new NpcRank(Integer.parseInt(s[2]),s[3]));
                            }
                            case "RPG" -> {
                                if(s.length==14)rpg=new Rpg(Integer.parseInt(s[1]),
                                    Long.parseLong(s[2]),Long.parseLong(s[3]),
                                    Long.parseLong(s[4]),Double.parseDouble(s[5]),
                                    Integer.parseInt(s[6]),Integer.parseInt(s[7]),
                                    Integer.parseInt(s[8]),Integer.parseInt(s[9]),
                                    Integer.parseInt(s[10]),Long.parseLong(s[11]),
                                    Integer.parseInt(s[12]),Integer.parseInt(s[13]));
                            }
                            case "INVENTORY" -> {
                                if(s.length==2){
                                    survivalInventory.clear();
                                    if(!s[1].equals("-"))for(String pair:s[1].split(",")){
                                        String[] pairData=pair.split("=");
                                        if(pairData.length==2)survivalInventory.put(
                                            pairData[0],Integer.parseInt(pairData[1]));
                                    }
                                }
                            }
                            case "NPC" -> {
                                NpcEvent event=decodeNpc(s);
                                if(event!=null)npcs.add(event);
                            }
                            case "SHOT" -> {
                                if(s.length==7)shots.add(new ShotEvent(Long.parseLong(s[1]),
                                    Boolean.parseBoolean(s[2]),s[3],Integer.parseInt(s[4]),
                                    Integer.parseInt(s[5]),Integer.parseInt(s[6])));
                            }
                            case "BUILD_RESULT" -> {
                                if(s.length==5)buildResults.add(new BuildEvent(Integer.parseInt(s[1]),
                                    s[2],Integer.parseInt(s[3]),Integer.parseInt(s[4])));
                            }
                            case "CAR" -> {
                                if(s.length==9){
                                    Car car=new Car(Integer.parseInt(s[1]),Double.parseDouble(s[2]),
                                        Double.parseDouble(s[3]),Double.parseDouble(s[4]),Double.parseDouble(s[5]),
                                        Double.parseDouble(s[6]),Integer.parseInt(s[7]),Integer.parseInt(s[8]));
                                    if(Double.isFinite(car.x())&&Double.isFinite(car.y())&&
                                       Double.isFinite(car.heading())&&Double.isFinite(car.speed())&&
                                       Double.isFinite(car.fuel()))cars.put(car.id(),car);
                                }
                            }
                            case "TRUCK_CARGO" -> {
                                if(s.length==3){
                                    int car=Integer.parseInt(s[1]);
                                    if(s[2].equals("NONE"))truckCargo.remove(car);
                                    else if(s[2].equals("METAL_STOCK")||
                                        s[2].equals("MACHINE_PARTS"))truckCargo.put(car,s[2]);
                                }
                            }
                            case "CARGO_YARD" -> {
                                if(s.length==6)cargoYards.put(Integer.parseInt(s[1]),
                                    new CargoYard(Integer.parseInt(s[1]),Integer.parseInt(s[2]),
                                        Integer.parseInt(s[3]),s[4],Integer.parseInt(s[5])));
                            }
                            case "CARGO_DROP" -> {
                                if(s.length==5)cargoDrops.put(Integer.parseInt(s[1]),
                                    new CargoDrop(Integer.parseInt(s[1]),Double.parseDouble(s[2]),
                                        Double.parseDouble(s[3]),s[4]));
                            }
                            case "CARGO_DROP_IDS" -> {
                                if(s.length==2){
                                    if(s[1].equals("-"))cargoDrops.clear();
                                    else{
                                        java.util.HashSet<Integer> active=new java.util.HashSet<>();
                                        for(String text:s[1].split(","))active.add(Integer.parseInt(text));
                                        cargoDrops.keySet().removeIf(id->!active.contains(id));
                                    }
                                }
                            }
                            case "CARGO_DROP_TAKEN" -> {
                                if(s.length==2)cargoDrops.remove(Integer.parseInt(s[1]));
                            }
                            case "CAMP_STOCK" -> {
                                if(s.length==2){
                                    campStock.clear();
                                    if(!s[1].equals("-"))for(String entry:s[1].split(",")){
                                        String[] pair=entry.split("=");
                                        if(pair.length==2)campStock.put(pair[0],Integer.parseInt(pair[1]));
                                    }
                                }
                            }
                            case "FACTORY_RESULT" -> {
                                if(s.length==2&&factoryResults.size()<32)factoryResults.add(s[1]);
                            }
                            case "PRODUCTION_OVERVIEW" -> {
                                if(s.length<4)continue;
                                int page=Integer.parseInt(s[1]);
                                int total=Integer.parseInt(s[2]);
                                int count=Integer.parseInt(s[3]);
                                // The seven-field legacy packet still decodes; the new
                                // eight-field packet includes host recovery guidance.
                                int fields=s.length==4+count*8?8:7;
                                if(page<0||page>10_000||total<0||total>100_000||
                                   count<0||count>ArenaSystems.OVERVIEW_PAGE_SIZE||
                                   s.length!=4+count*fields)continue;
                                boolean safe=true;
                                java.util.List<ArenaSystems.ProductionEntry> entries=
                                    new java.util.ArrayList<>();
                                for(int i=0;i<count;i++){
                                    int offset=4+i*fields;
                                    int index=Integer.parseInt(s[offset]);
                                    int completed=Integer.parseInt(s[offset+6]);
                                    if(index<0||completed<0){
                                        safe=false;break;
                                    }
                                    for(int k=1;k<=5;k++){
                                        String field=s[offset+k];
                                        if(field.length()>90||
                                           !field.matches("[A-Za-z0-9_-]+")){
                                            safe=false;break;
                                        }
                                    }
                                    if(fields==8&&
                                       (s[offset+7].length()>90||
                                        !s[offset+7].matches("[A-Za-z0-9_-]+")))
                                        safe=false;
                                    if(!safe)break;
                                    entries.add(new ArenaSystems.ProductionEntry(index,
                                        s[offset+1],s[offset+2],s[offset+3],
                                        s[offset+4],s[offset+5],completed,
                                        fields==8?s[offset+7]:"-"));
                                }
                                if(!safe||entries.size()>total)continue;
                                productionOverview=new ArenaSystems.ProductionOverview(
                                    page,total,java.util.List.copyOf(entries));
                            }
                            case "CONVEYOR_INSPECTION" -> {
                                if(s.length!=10)continue;
                                boolean safe=true;
                                for(int j=1;j<10;j++)
                                    if(s[j].length()>90||!s[j].matches("[A-Za-z0-9_-]+")){
                                        safe=false;break;
                                    }
                                if(!safe)continue;
                                long elapsed=Long.parseLong(s[5]);
                                long duration=Long.parseLong(s[6]);
                                int load=Integer.parseInt(s[7]);
                                int stock=Integer.parseInt(s[8]);
                                int free=Integer.parseInt(s[9]);
                                if(elapsed<0||duration<0||load<0||stock<0||free<0||
                                   elapsed>ConveyorLogistics.TICK_MS||
                                   duration>ConveyorLogistics.TICK_MS||
                                   stock>CampStockpile.MAX_UNITS||
                                   free>CampStockpile.MAX_UNITS)continue;
                                conveyorInspection=new ArenaSystems.ConveyorInspection(
                                    s[1],s[2],s[3],s[4],elapsed,duration,load,stock,free);
                            }
                            case "FACTORY_INSPECTION" -> {
                                if(s.length!=9)continue;
                                boolean safe=true;
                                for(int j=1;j<9;j++)
                                    if(s[j].length()>90||!s[j].matches("[A-Za-z0-9_-]+")){
                                        safe=false;break;
                                    }
                                if(!safe)continue;
                                long elapsed=Long.parseLong(s[5]);
                                long duration=Long.parseLong(s[6]);
                                int completed=Integer.parseInt(s[7]);
                                if(elapsed<0||duration<0||completed<0)continue;
                                factoryInspection=new ArenaSystems.FactoryInspection(
                                    s[1],s[2],s[3],s[4],elapsed,duration,completed,s[8]);
                            }
                            case "STOCK_RESULT" -> {
                                if(s.length==2&&campStockResults.size()<32)
                                    campStockResults.add(s[1]);
                            }
                            case "CARGO_RESULT" -> {
                                if(s.length==3)cargoResults.add(s[1]+"|"+s[2]);
                            }
                            case "CARGO_LAYDOWN_RESULT" -> {
                                if(s.length!=3)continue;
                                int loads=Integer.parseInt(s[2]);
                                if(s[1].equals("STORED")&&loads>=1&&loads<=CargoHaulage.LAYDOWN_CAPACITY)
                                    cargoLaydownResults.add(new CargoLaydownResult(true,loads));
                                else if(s[1].equals("FULL")&&loads==CargoHaulage.LAYDOWN_CAPACITY)
                                    cargoLaydownResults.add(new CargoLaydownResult(false,loads));
                            }
                            case "FREIGHT_BAY_RESULT" -> {
                                if(s.length==2)freightBayResults.add(ArenaSystems.FreightBayDeliveryStatus.valueOf(s[1]));
                            }
                            case "CARGO_LAYDOWN_TAKE_RESULT" -> {
                                if(s.length!=4)continue;
                                var status=ArenaSystems.LaydownWithdrawalStatus.valueOf(s[1]);
                                SurvivalCrafting.Item item=s[2].equals("-")?null:SurvivalCrafting.Item.valueOf(s[2]);
                                int loads=Integer.parseInt(s[3]);
                                boolean taken=status==ArenaSystems.LaydownWithdrawalStatus.TAKEN;
                                if((status==ArenaSystems.LaydownWithdrawalStatus.INVALID_ITEM?item==null:
                                    CargoHaulage.laydownFreight(item))&&
                                    (taken?loads>=0&&loads<CargoHaulage.LAYDOWN_CAPACITY:loads==-1))
                                    cargoLaydownWithdrawals.add(new CargoLaydownWithdrawal(status,item,loads));
                            }
                            case "RIDE_RESULT" -> {
                                if(s.length==2)rideResults.add(s[1]);
                            }
                            case "AUTH_OK" -> {
                                if(s.length==2)accountKey=s[1];
                            }
                            case "AUTH_DENIED" -> {connected=false;}
                            case "SESSION_END" -> {
                                var reason=HostDisconnect.read(line);
                                if(reason!=null){
                                    hostDisconnect=reason;
                                    return;
                                }
                            }
                            case "PONG" -> {
                                if(s.length==2){
                                    long nonce=Long.parseLong(s[1]);
                                    if(nonce==waitingPing&&pingSentNanos!=0){
                                        roundTripMs=Math.max(0,TimeUnit.NANOSECONDS.toMillis(
                                            System.nanoTime()-pingSentNanos));
                                        waitingPing=-1;
                                    }
                                }
                            }
                            case "SPAWNS" -> {
                                if(s.length==4)spawnScores=new int[]{
                                    Integer.parseInt(s[1]),Integer.parseInt(s[2]),Integer.parseInt(s[3])};
                            }
                            case "RESPAWN_TIMER" -> {
                                if(s.length==2){
                                    respawnRemainingMs=Math.max(0,Long.parseLong(s[1]));
                                    respawnTimerReceivedAt=System.nanoTime();
                                }
                            }
                            case "RESPAWN_RESULT" -> {
                                if(s.length==3)respawnResults.add(s[2]);
                            }
                            case "SELF" -> {
                                if(s.length!=16&&s.length!=19)continue;
                                CityTraversal.Pose pose=decodeWalk(s,12,16);
                                if(pose==null)continue;
                                var previous = self;
                                var received = new Self(Integer.parseInt(s[1]),Integer.parseInt(s[2]),
                                    Integer.parseInt(s[3]),Integer.parseInt(s[4]),Integer.parseInt(s[5]),
                                    Integer.parseInt(s[6]),Integer.parseInt(s[7]),Integer.parseInt(s[8]),
                                    Integer.parseInt(s[9]),Integer.parseInt(s[10])!=0,Integer.parseInt(s[11]),
                                    pose.x(),pose.y(),Double.parseDouble(s[14]),
                                    ArenaSystems.opacity(Double.parseDouble(s[15])),
                                    pose.elevation(),pose.level(),pose.stair());
                                if (received.dead() || received.stair() >= 0 ||
                                    (previous != null && previous.level() != received.level())) {
                                    fearScentReceipt = null;
                                    listeningPulse = null;
                                }
                                if (received.dead()) listeningActiveUntil = 0;
                                self = received;
                            }
                            default -> {}
                        }
                    }catch(NumberFormatException ignored){}
                }
            }catch(IOException ignored){}
            finally{try{close();}catch(IOException ignored){}}
        },"Veil-LAN-reader");
        t.setDaemon(true);t.start();
    }
    private void decodeListeningHorror(String[] packet) {
        long now = System.nanoTime();
        switch (packet[0]) {
            case "LISTEN_HORROR_COOLDOWN" -> {
                if (packet.length != 2 || !PlayerAppearance.isHarrower(selectedRoleId)) return;
                long cooldown = Long.parseLong(packet[1]);
                if (cooldown >= 0 && cooldown <= ListeningHorror.COOLDOWN_MS)
                    listeningCooldownUntil = now + TimeUnit.MILLISECONDS.toNanos(cooldown);
            }
            case "LISTEN_HORROR_RESULT" -> {
                if (packet.length != 5) return;
                long sequence = Long.parseLong(packet[1]), active = Long.parseLong(packet[3]);
                long cooldown = Long.parseLong(packet[4]);
                if (sequence <= lastListeningResult || sequence > listeningHorrorRequests.get() || active < 0
                    || active > ListeningHorror.ACTIVE_MS || cooldown < 0 || cooldown > ListeningHorror.COOLDOWN_MS)
                    return;
                ListeningHorror.Status status;
                try { status = ListeningHorror.Status.valueOf(packet[2]); }
                catch (IllegalArgumentException invalid) { return; }
                if ((status == ListeningHorror.Status.OK) != (active > 0) ||
                    (status == ListeningHorror.Status.OK && !PlayerAppearance.isHarrower(selectedRoleId))) return;
                lastListeningResult = sequence;
                listeningCooldownUntil = now + TimeUnit.MILLISECONDS.toNanos(cooldown);
                if (status == ListeningHorror.Status.OK) {
                    listeningSequence = sequence;
                    listeningActiveUntil = now + TimeUnit.MILLISECONDS.toNanos(active);
                }
                listeningDenial.set(status == ListeningHorror.Status.OK ? null : status);
            }
            case "LISTEN_HORROR_PULSE" -> {
                var current = self;
                if (packet.length != 3 || current == null || current.dead() || current.stair() >= 0
                    || !PlayerAppearance.isHarrower(selectedRoleId)) return;
                long sequence = Long.parseLong(packet[1]);
                int directions = Integer.parseInt(packet[2]);
                if (sequence > 0 && (sequence == listeningSequence || sequence == listeningHorrorRequests.get())
                    && directions >= 0 && directions <= ListeningHorror.MAX_MASK)
                    listeningPulse = new ListeningPulse(sequence, directions,
                        now + TimeUnit.MILLISECONDS.toNanos(ListeningHorror.PULSE_MS));
            }
            default -> { }
        }
    }

    private void decodeSkitterReceipt(String[] packet){
        long sequence=Long.parseLong(packet[1]),cooldown=Long.parseLong(packet[8]);
        if(sequence<=lastSkitterReceipt||sequence>skitterIds.get()||cooldown<0||cooldown>MAX_SKITTER_COOLDOWN_MS)
            return;
        SkitterStatus status;
        try{status=SkitterStatus.valueOf(packet[2]);}
        catch(IllegalArgumentException invalid){return;}
        var pose=decodeWalk(packet,3,5);
        if(pose==null||(status==SkitterStatus.OK&&
            (cooldown==0||pose.elevation()!=0||pose.level()!=0||pose.stair()!=-1)))return;
        lastSkitterReceipt=sequence;
        skitterCooldown=new SkitterCooldown(cooldown,System.nanoTime());
        skitterResults.add(new SkitterResult(sequence,status,pose,cooldown));
    }
    public Self self(){return self;}
    public String accountKey(){return accountKey;}
    public int[] spawnScores(){return spawnScores.clone();}
    public boolean connected(){return connected;}
    public String disconnectTitle(){
        var reason=hostDisconnect;
        return reason==null?"HOST CONNECTION LOST":reason.title();
    }
    public long roundTripMs(){return roundTripMs;}
    private synchronized void send(String s){
        if(!connected)return;
        writer.println(s);
        if(writer.checkError())connected=false;
    }
    public synchronized void ping(){
        if(!connected)return;
        long nonce=pingIds.incrementAndGet();
        waitingPing=nonce;pingSentNanos=System.nanoTime();
        send("PING|"+nonce);
    }
    public void choose(int id){send("CHOOSE|"+id);}
    public boolean selectRole(String roleId){
        if(!connected||!actorRole||!PlayerAppearance.isHarrower(roleId))return false;
        send("ROLE_SELECT|"+roleId);
        return true;
    }
    public synchronized long listenHorror() {
        if (!connected || !listeningHorrorSupported || !PlayerAppearance.isHarrower(selectedRoleId)) return 0;
        long sequence = listeningHorrorRequests.incrementAndGet();
        send("LISTEN_HORROR|" + sequence);
        return sequence;
    }
    public synchronized long skitter(){
        if(!connected||!actorRole)return 0;
        long sequence=skitterIds.incrementAndGet();
        send("SKITTER|"+sequence);
        return sequence;
    }
    public void state(double x,double y,double angle,int stanceFlags){send("STATE|"+x+"|"+y+"|"+angle+"|"+stanceFlags);}
    public long fire(int gun){
        long sequence=shotIds.incrementAndGet();
        send("FIRE|"+sequence+"|"+gun);
        return sequence;
    }
    public void arsenalFire(boolean alt){send("ARS_FIRE|"+shotIds.incrementAndGet()+"|"+(alt?1:0));}
    public void arsenalSelect(int weapon){send("ARS_SELECT|"+weapon);}
    public void arsenalReload(){send("ARS_RELOAD");}
    public void arsenalRelease(){send("ARS_RELEASE");}
    public void arsenalPickup(int index){send("ARS_PICKUP|"+index);}
    public void arsenalCraft(int recipe){send("ARS_CRAFT|"+recipe);}
    public void arsenalUpgrade(){send("ARS_UPGRADE");}
    public void pickup(int index){send("PICKUP|"+index);}
    public void useMedkit(){send("MEDKIT");}
    public void reload(int weapon){send("RELOAD|"+weapon);}
    public void ability(){send("ABILITY");}
    public void build(int kind){send("BUILD|"+kind);}
    public void fieldCraft(int role){send("FIELD_CRAFT|"+role);}
    public void fieldThrow(int role){send("FIELD_THROW|"+role);}
    public void respawn(int index){send("RESPAWN|"+index);}
    public String citySceneRevision(){return cityScene==null?null:cityScene.revision();}
    World createWorld(){
        // Play with the same world whose derived result was checked before admission.
        return verifiedCityWorld==null?new World(seed,cityVersion):verifiedCityWorld;
    }
    public void sceneReady(){send(cityScene==null?"SCENE_READY":CitySceneWire.ready(cityScene.revision()));}
    public void useSupply(String item){send("CONSUME|"+item);}
    public void craftHand(String recipeId){send("CRAFT_HAND|"+recipeId);}
    public void craftFire(String recipeId){send("CRAFT_FIRE|"+recipeId);}
    public void craftWorkbench(String recipeId){send("CRAFT_BENCH|"+recipeId);}
    public void harvest(int nodeId){send("HARVEST|"+nodeId);}
    public void scavenge(int nodeId){send("SCAVENGE|"+nodeId);}
    public void dropItem(String item,int amount){send("DROP_ITEM|"+item+"|"+amount);}
    public void takeGround(long id){send("GET_DROP|"+id);}
    public void tradeItem(int recipient,String item,int amount){
        send("TRADE_ITEM|"+recipient+"|"+item+"|"+amount);
    }
    public void selectFaction(CharacterRoster.Faction chosen){send("FACTION_JOIN|"+chosen.name());}
    public void createCrew(String name){send("CREW_CREATE|"+name);}
    public void inviteCrew(int targetPlayerId){send("CREW_INVITE|"+targetPlayerId);}
    public void acceptCrew(){send("CREW_ACCEPT");}
    public void leaveCrew(){send("CREW_LEAVE");}
    public void promoteCrew(int memberId){send("CREW_PROMOTE|"+memberId);}
    public void kickCrew(int memberId){send("CREW_KICK|"+memberId);}
    public void transferCrew(int successorId){send("CREW_TRANSFER|"+successorId);}
    public void disbandCrew(){send("CREW_DISBAND");}
    public int drivenCar(){
        for(Car car:cars.values())if(car.driverId()==id)return car.id();
        return -1;
    }
    public void ride(int index){send("RIDE|"+index);}
    public void exitCar(){send("EXIT");}
    public void drive(double throttle,double steering){send("DRIVE|"+throttle+"|"+steering);}
    public void loadCargo(int truck,int yard){send("CARGO_LOAD|"+truck+"|"+yard);}
    public void unloadCargo(int truck){send("CARGO_UNLOAD|"+truck);}
    public void withdrawLaydownFreight(SurvivalCrafting.Item item){send("CARGO_LAYDOWN_TAKE|"+item.name());}
    public void requestCampStock(){send("STOCK_QUERY");}
    public void refuelSteam(){send("REFUEL_STEAM");}
    public void chargeGenerator(){send("CHARGE_GENERATOR");}
    public void programConveyor(String item){programConveyor(item,false);}
    public void programConveyor(String item,boolean reverse){
        send("AUTOMATION_ROUTE|"+item+"|"+
            (reverse?"EAST_TO_WEST":"WEST_TO_EAST"));
    }
    public void startFactionBatch(){send("FACTION_PRODUCE");}
    public void startFactionBatch(String recipe){send("FACTION_PRODUCE|"+recipe);}
    public void queueAutomation(String recipe){send("AUTOMATION_QUEUE|"+recipe);}
    public void inspectFactionBatch(){send("FACTORY_QUERY");}
    public void inspectFactory(){
        factoryInspection=null;send("FACTORY_INSPECT");
    }
    public void inspectConveyor(){
        conveyorInspection=null;send("CONVEYOR_INSPECT");
    }
    public void requestProductionOverview(int page){
        if(page<0||page>10_000)return;
        productionOverview=null;
        send("PRODUCTION_OVERVIEW|"+page);
    }
    public void transferCampStock(boolean taking,String item,int amount){
        send((taking?"STOCK_TAKE":"STOCK_PUT")+"|"+item+"|"+amount);
    }
    public void recoverCargo(int truck,int drop){send("CARGO_RECOVER|"+truck+"|"+drop);}

    @Override public void close()throws IOException{connected=false;socket.close();}
}
