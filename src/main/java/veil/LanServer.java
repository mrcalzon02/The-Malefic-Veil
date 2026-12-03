package veil;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Host-authoritative LAN match protocol v2: visibility, hits, inventory, pickups,
 * healing, sanity, structures and NPCs are simulated by one ArenaSystems instance.
 */
public final class LanServer implements AutoCloseable {
    private final ServerSocket listener;
    private final hbnet.Hbnet.Server secureTransport;
    private final Set<Socket> transports=ConcurrentHashMap.newKeySet();
    private final ExecutorService workers=Executors.newCachedThreadPool();
    private final ScheduledExecutorService ticks=Executors.newSingleThreadScheduledExecutor();
    private final ScheduledExecutorService saves=Executors.newSingleThreadScheduledExecutor();
    private final Semaphore connectionSlots;
    private final HostModeration moderation;
    private final Path dataDirectory;
    private final long startup=System.currentTimeMillis();
    private final ConcurrentMap<Integer,Peer> connections=new ConcurrentHashMap<>();
    public final ArenaSystems match;
    private final CityOpeningHostLease worldHostLease;
    private final HostCitySceneSelection cityScene;
    private final String citySceneOffer;
    /** Read-only world-water geometry, loaded from this host's saved world directory. */
    public final HostWorldWater authoredWater;
    public final ContinentSectors continentSectors;
    public final WorldHarvesting harvesting;
    public final CityLootEconomy loot;
    public final FactionAiDirector ai;
    private final VeilWeather weather;
    private volatile boolean running=true;
    private int nextId;
    private static final class Peer {
        int id;
        Socket socket;
        PrintWriter out;
        LanOutbox outbound;
        Thread connectionWorker;
        volatile boolean authenticated;
        volatile boolean cityFloors,actorStyle,actorMotion,actorRole,fearScent,listeningHorror;
        volatile boolean actorEquipment;
        long lastSkitter,lastListeningHorror;
        int commands;
        long commandWindow=System.nanoTime();
        double lastResourceX=Double.NaN,lastResourceY=Double.NaN;
        String lastInventoryDeathId="";
        void send(String message){
            // Only this peer's own socket worker may wait for snapshot capacity.
            // Host simulation ticks and broadcasts remain nonblocking.
            if(Thread.currentThread()==connectionWorker)outbound.sendReliable(message);
            else outbound.send(message);
        }
    }
    public LanServer(int port,long seed)throws IOException {this(port,seed,null,false);}
    public LanServer(int port,long seed,Path saveDir)throws IOException {
        this(port,seed,saveDir,Boolean.getBoolean("veil.hardcore"));
    }
    /** Persisted world rule: hardmode cannot change across restarts without migration. */
    public LanServer(int port,long seed,Path saveDir,boolean hardcore)throws IOException {
        this(port,seed,saveDir,hardcore,HostAiSettings.fromProperties());
    }
    /** Explicit host AI settings, validated before binding the listening socket. */
    public LanServer(int port,long seed,Path saveDir,boolean hardcore,
                     HostAiSettings.Rules aiSettings)throws IOException {
        this(port,seed,saveDir,hardcore,aiSettings,null);
    }
    /** Secure admission precedes world allocation. Same persistent host, never a second simulation. */
    public LanServer(int port,long seed,Path saveDir,boolean hardcore,
                     HostAiSettings.Rules aiSettings,hbnet.Hbnet.Server transport)throws IOException {
        secureTransport=transport;
        dataDirectory=saveDir;
        int playerLimit=32;
        CityLayout.Version cityVersion=CityLayout.Version.LEGACY;
        WorldCreationConfig creation=null;
        if(saveDir!=null&&Files.exists(saveDir.resolve("world.properties"))){
            creation=WorldCreationConfig.load(saveDir);
            if(creation.seed()!=seed||creation.hardcore()!=hardcore||
                creation.aiPopulation()!=aiSettings.count())
                throw new IOException("World rules differ from persisted creation settings");
            playerLimit=creation.maxPlayers();
            cityVersion=creation.cityLayout();
        }
        if(creation==null&&saveDir!=null&&Files.exists(
            saveDir.resolve(HostCitySceneSelection.FILE_NAME),LinkOption.NOFOLLOW_LINKS))
            throw new IOException("A selected City A scene requires a named saved world");
        worldHostLease=saveDir==null?null:CityOpeningHostLease.acquire(Files.createDirectories(saveDir));
        VeilWeather openedWeather=null;
        ServerSocket boundListener=null;
        try{
            cityScene=creation==null?null:HostCitySceneSelection.load(creation);
            World world=new World(seed,cityVersion);
            if(cityScene!=null)world=cityScene.resolve(creation,world);
            citySceneOffer=cityScene==null?null:CitySceneWire.offer(cityScene);
            connectionSlots=new Semaphore(playerLimit);
            // Bot accounts/groups/claims are durable identities. Changing roster
            // numbers or factions at restart requires an explicit migration.
            HostAiSettings.Rules boundAI=HostAiSettings.bind(saveDir,aiSettings);
            boolean active=HostRules.bind(saveDir,hardcore);
            moderation=saveDir==null?null:new HostModeration(saveDir);
            match=new ArenaSystems(world,active);
            authoredWater=new HostWorldWater(saveDir,seed);
            ContinentLayout continent=match.world.continent();
            continentSectors=new ContinentSectors(continent,new ContinentPopulation(continent));
            harvesting=match.wilderness();
            loot=match.cityLoot;
            // One atmospheric simulation per connected world, NOT per player or
            // separate city/wilderness scene. Dedicated hosts do not load GLBs/audio.
            weather=openedWeather=new VeilWeather(seed,Path.of("."),false);
            if(saveDir!=null){
                HostCheckpoint.load(match,saveDir);
                harvesting.loadLegacyIfNeeded(saveDir);
            }
            ai=new FactionAiDirector(match,harvesting,boundAI);
            // Bot inventories also live in the paired accounts file. The old
            // mirror is only an input when opening a pre-V13 save.
            if(saveDir!=null&&!harvesting.restoredFromCheckpoint())ai.load(saveDir);
            listener=boundListener=transport!=null?transport.listen(System.getProperty("veil.bind","127.0.0.1"),port):saveDir==null?new ServerSocket(port):
                new ServerSocket(port,32,InetAddress.getByName(System.getProperty("veil.bind","127.0.0.1")));
            startHostTasks();
        }catch(IOException|RuntimeException|Error failure){
            running=false;
            try(worldHostLease; ServerSocket socket=boundListener; VeilWeather atmosphere=openedWeather){
                ticks.shutdownNow();saves.shutdownNow();workers.shutdownNow();
            }catch(IOException|RuntimeException|Error cleanup){
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }
    private long lastFearScentSampleNanos = System.nanoTime();

    private boolean fearScentSampleDue() {
        long now = System.nanoTime();
        if (now - lastFearScentSampleNanos < TimeUnit.MILLISECONDS.toNanos(FearScent.SAMPLE_MS)) return false;
        lastFearScentSampleNanos = now;
        return true;
    }

    private void startHostTasks(){
        if(dataDirectory!=null){
            saves.scheduleWithFixedDelay(()->{
                try{saveAll();}
                catch(Exception e){System.err.println("AUTOSAVE FAILED: "+e);audit("autosave_failure "+e.getClass().getSimpleName());}
            },60,60,TimeUnit.SECONDS);
        }
        ticks.scheduleAtFixedRate(()->{
            try {
                match.advance(100);
                harvesting.advance(100);
                loot.expire(System.currentTimeMillis());
                ai.advance(100);
                synchronized(weather){
                    if(running)weather.tick(.1,match.world.spawns[0][0],
                        match.world.spawns[0][1],0,1);
                }
                if(match.time()%2000==0)broadcast(weatherPacket(),-1);
                boolean sampleFearScent = fearScentSampleDue();
                for(Peer p:connections.values()){
                    ArenaSystems.Player self;
                    synchronized(match){
                        self=match.player(p.id);
                        if(self!=null){
                            if(!self.lastDeathEventId.equals(p.lastInventoryDeathId)){
                                p.send(inventoryPacket(self));
                                p.lastInventoryDeathId=self.lastDeathEventId;
                            }
                            p.send(selfPacket(self,p.cityFloors));
                        }
                    }
                    if(self!=null){
                        if (sampleFearScent && p.fearScent && match.selectedRoleId(p.id) != null) {
                            FearScent scent = match.fearScent(p.id);
                            p.send("FEAR_SCENT|" + (scent == null ? "NONE" : scent.name()));
                        }
                        if (p.listeningHorror) {
                            var pulse = match.pollListeningHorror(p.id);
                            if (pulse != null) p.send("LISTEN_HORROR_PULSE|" + pulse.sequence() + "|" + pulse.directions());
                        }
                        // Hunger, hydration and life-streak XP change over time,
                        // even with no new player command. Keep UI status live.
                        if(match.time()%2000==0)p.send(progressionPacket(self));
                        ArsenalSystems.View arsenal=match.arsenal.view(p.id);
                        if(arsenal!=null)p.send(ArsenalWire.state(arsenal,match.time()));
                        if(!Double.isFinite(p.lastResourceX)||
                           Math.hypot(self.x-p.lastResourceX,self.y-p.lastResourceY)>12||
                           match.time()%5000==0)syncResources(p,self);
                        if(self.dead){
                            List<ArenaSystems.SpawnRisk> risks=match.spawnRisks(p.id);
                            p.send("SPAWNS|"+risks.get(0).score()+"|"+risks.get(1).score()+"|"+risks.get(2).score());
                            p.send("RESPAWN_TIMER|"+match.respawnRemainingMs(p.id));
                        }
                    }
                }
                var effects=match.arsenal.effects();
                String currentEffects=ArsenalWire.effects(effects);
                String legacyEffects=effects.stream().anyMatch(effect->effect.elevation()>0)?
                    ArsenalWire.effects(effects,false):currentEffects;
                for(Peer peer:connections.values())peer.send(peer.cityFloors?currentEffects:legacyEffects);
                for(ArenaSystems.Player p:match.roster())broadcastPlayer(p);
                if(match.time()%2000==0)
                    for(var bot:ai.views())broadcast(aiPacket(bot),-1);
                for(Vehicles.State car:match.vehicles.states())broadcast(carPacket(car),-1);
                if(match.time()%500==0){
                    for(Vehicles.State car:match.vehicles.states())
                        broadcast(cargoTruckPacket(car),-1);
                    for(CargoHaulage.Site yard:match.cargo.sites())
                        broadcast(cargoYardPacket(yard),-1);
                    broadcast(cargoDropIdsPacket(),-1);
                    for(CargoHaulage.Drop drop:match.cargo.drops())
                        broadcast(cargoDropPacket(drop),-1);
                }
                if(match.time()%500==0)for(ThrownDeployables.View f:match.thrown.views())
                    broadcast("FIELD|"+f.id()+"|"+f.blueprint()+"|"+f.x()+"|"+f.y()+"|"+
                        f.z()+"|"+f.hp()+"|"+f.remainingMs()+"|"+(f.flying()?1:0),-1);
                // One bounded operating-state audio snapshot per peer, not
                // more DEVICE packets or an independently running machine.
                if(match.time()%500==0)
                    for(Peer peer:connections.values()){
                        ArenaSystems.Player listener=match.player(peer.id);
                        if(listener!=null)
                            peer.send(GpuMachineWire.encode(GpuMachineWire.nearby(
                                match.world.devices,listener.x,listener.y)));
                    }
                for(int gone:match.thrown.drainRemoved())
                    broadcast("FIELD_GONE|"+gone,-1);
                for(ThrownDeployables.Burst burst:match.thrown.drainBursts())
                    broadcast("FIELD_BURST|"+burst.x()+"|"+burst.y()+"|"+burst.faction(),-1);
                if(match.time()%500==0)for(int i=0;i<match.world.devices.size();i++){
                    World.Device d=match.world.devices.get(i);
                    broadcast("DEVICE|"+i+"|"+d.kind+"|"+d.x+"|"+d.y+"|"+d.hp,-1);
                    if(d.kind==ArenaSystems.FIELD_BENCH)
                        broadcast("ARS_BENCH|"+i+"|"+d.tier,-1);
                }
                for(int i=0;i<match.world.npcs.size();i++){
                    World.Npc n=match.world.npcs.get(i);
                    broadcast(npcPacket(i,n),-1);
                }
            }catch(RuntimeException e){
                System.err.println("Arena tick failed: "+e);
                DesktopDiagnostics.note("HOST_TICK_FAILURE "+e);
            }
        },100,100,TimeUnit.MILLISECONDS);
        workers.execute(()->{
            while(running)try{
                Socket s=listener.accept();
                if(!connectionSlots.tryAcquire()){s.close();continue;}
                transports.add(s);
                workers.execute(()->{
                    try{serve(s);}finally{transports.remove(s);connectionSlots.release();}
                });
            }catch(IOException e){if(running)System.err.println("Accept failed (NET-04)");}
        });
    }
    private synchronized int id(){return ++nextId;}
    private void broadcast(String message,int except){
        for(Peer q:connections.values())if(q.id!=except)q.send(message);
    }
    /** Nearby harvestable geometry is ordinary shared-world entity interest. */
    private void syncResources(Peer peer,ArenaSystems.Player actor){
        peer.send("RESOURCE_RESET");
        for(var node:harvesting.nearby(actor.x,actor.y,55)){
            peer.send("RESOURCE_NODE|"+node.id()+"|"+harvesting.nodeX(node)+"|"+
                harvesting.nodeY(node)+"|"+node.type()+"|"+
                node.remaining()+"|"+node.capacity());
        }
        peer.lastResourceX=actor.x;peer.lastResourceY=actor.y;
    }
    private String weatherPacket(){
        synchronized(weather){
            return "WEATHER|"+weather.current()+"|"+weather.timeOfDay();
        }
    }
    /** Dedicated-host console authority; clients cannot forge weather packets. */
    public String weatherStatus(){
        synchronized(weather){
            return weather.current()+" at daylight="+String.format(Locale.ROOT,"%.4f",weather.timeOfDay());
        }
    }
    public String setWeatherPreset(String name){
        synchronized(weather){
            // Validate before mutating auto scheduling: unknown operator input
            // must not silently disable the active climate simulation.
            weather.setPreset(name,8);
            weather.autoWeather(false,240,.55,65);
        }
        broadcast(weatherPacket(),-1);
        audit("weather_preset "+name);
        return weatherStatus();
    }
    public String resumeAutoWeather(){
        synchronized(weather){weather.autoWeather(true,240,.55,65);}
        audit("weather_auto");
        return "Automatic weather enabled; "+weatherStatus();
    }
    private static String aiPacket(FactionAiDirector.View bot){
        return "AI_ACTOR|"+bot.id()+"|"+bot.faction()+"|"+bot.level()+
            "|"+bot.group()+"|"+bot.activity()+"|"+bot.buildings()+"|"+bot.duty();
    }
    public String aiStatus(){
        StringJoiner j=new StringJoiner("; ",ai.settings().description()+" ", "");
        for(var bot:ai.views())j.add(bot.id()+":"+bot.faction().name().replace("THE_","")+
            ":"+bot.duty()+":"+bot.activity()+":lv"+bot.level()+
            ":base"+bot.buildings()+":bag"+bot.carried()+
            ":crew"+bot.group()+":at("+Math.round(bot.x())+","+Math.round(bot.y())+")");
        return j.toString();
    }
    /** Host-owned combat phase is part of the same NPC snapshot; no client
     * may choose the target, windup duration or apply NPC damage. */
    static String npcPacket(int index,World.Npc npc){
        return "NPC|"+index+"|"+npc.x+"|"+npc.y+"|"+npc.hp+
            "|"+npc.attackPhase+"|"+npc.attackTargetId;
    }
    private static String walkingSuffix(CityTraversal.Pose pose,boolean cityFloors){
        return cityFloors?"|"+pose.elevation()+"|"+pose.level()+"|"+pose.stair():"";
    }
    private record PeerPackets(String legacy,String floors,String styled,String animated,String typed,
                               String equipped){
        String forPeer(Peer peer){
            if(peer.actorEquipment)return equipped;
            if(peer.actorRole)return typed;
            if(peer.actorMotion)return animated;
            return peer.actorStyle?styled:peer.cityFloors?floors:legacy;
        }
    }
    private PeerPackets peerPackets(ArenaSystems.Player actor){
        synchronized(match){
            CityTraversal.Pose pose=actor.walkingPose();
            String prefix="PEER|"+actor.id+"|"+pose.x()+"|"+pose.y()+"|"+actor.angle+"|"+actor.hp+"|";
            String legacy=prefix+(actor.onGround()?actor.visibility:0)+"|"+actor.classId;
            String floors=prefix+actor.visibility+"|"+actor.classId+walkingSuffix(pose,true);
            if(actor.id<=0)return new PeerPackets(legacy,floors,floors,floors,floors,floors);
            var faction=match.factions.faction(actor.accountKey);
            var appearance=PlayerAppearance.resolve(faction,actor.classId);
            String styled=floors+appearanceSuffix(appearance);
            PlayerMotion motion=actor.motion(match.time());
            String motionSuffix="|"+motion.clip()+"|"+motion.sample();
            String animated=styled+motionSuffix;
            String selected=match.selectedRoleId(actor.id);
            String typed=selected==null?animated:
                floors+appearanceSuffix(PlayerAppearance.resolve(faction,actor.classId,selected))+motionSuffix;
            Peer owner=connections.get(actor.id);
            int held=owner!=null&&owner.authenticated?match.arsenal.heldWeapon(actor.id):-1;
            return new PeerPackets(legacy,floors,styled,animated,typed,typed+"|"+held);
        }
    }
    private static String appearanceSuffix(PlayerAppearance appearance){
        return "|"+appearance.factionId()+"|"+appearance.roleId()+"|"+appearance.appearanceId();
    }
    private void broadcastPlayer(ArenaSystems.Player actor){
        var packets=peerPackets(actor);
        for(Peer peer:connections.values())if(peer.id!=actor.id)peer.send(packets.forPeer(peer));
    }
    private static String carPacket(Vehicles.State car){
        return "CAR|"+car.id()+"|"+car.x()+"|"+car.y()+"|"+car.heading()+"|"+
            car.speed()+"|"+car.fuel()+"|"+car.hp()+"|"+car.driverId();
    }
    private String cargoTruckPacket(Vehicles.State car){
        Vehicles.Load load=match.vehicles.cargo(car.id());
        return "TRUCK_CARGO|"+car.id()+"|"+
            (load==null||load.resourceType()==null?"NONE":load.resourceType());
    }
    private static String cargoYardPacket(CargoHaulage.Site yard){
        return "CARGO_YARD|"+yard.id()+"|"+yard.x()+"|"+yard.y()+"|"+
            yard.resource()+"|"+yard.stock();
    }
    private String cargoDropIdsPacket(){
        List<CargoHaulage.Drop> drops=match.cargo.drops();
        if(drops.isEmpty())return "CARGO_DROP_IDS|-";
        StringJoiner names=new StringJoiner(",");
        for(CargoHaulage.Drop drop:drops)names.add(Integer.toString(drop.id()));
        return "CARGO_DROP_IDS|"+names;
    }
    private static String cargoDropPacket(CargoHaulage.Drop drop){
        return "CARGO_DROP|"+drop.id()+"|"+drop.x()+"|"+drop.y()+"|"+drop.resource();
    }
    private String progressionPacket(ArenaSystems.Player p){
        var v=p.progression.view();
        return "RPG|"+v.level()+"|"+v.experience()+"|"+v.nextLevelExperience()+
            "|"+v.aliveMs()+"|"+v.bonus()+
            "|"+v.skills().get(CharacterProgression.Skill.MARKSMANSHIP)+
            "|"+v.skills().get(CharacterProgression.Skill.ATHLETICS)+
            "|"+v.skills().get(CharacterProgression.Skill.ENGINEERING)+
            "|"+v.skills().get(CharacterProgression.Skill.SCAVENGING)+
            "|"+v.skills().get(CharacterProgression.Skill.SURVIVAL)+
            "|"+Math.max(0,p.protectedUntil-match.time())+
            "|"+p.survival.status().hunger()+"|"+p.survival.status().hydration();
    }
    private String campStockPacket(int player){
        StringJoiner items=new StringJoiner(",");
        match.nearbyCampStock(player).forEach((item,n)->items.add(item.name()+"="+n));
        return "CAMP_STOCK|"+(items.length()==0?"-":items.toString());
    }
    private static String inventoryPacket(ArenaSystems.Player p){
        StringJoiner content=new StringJoiner(",");
        for(var item:p.survival.inventory().entrySet())
            content.add(item.getKey().name()+"="+item.getValue());
        return "INVENTORY|"+(content.length()==0?"-":content.toString());
    }
    private String factionPacket(String account){
        CharacterRoster.Faction faction=match.factions.faction(account);
        FactionGroups.Crew crew=match.factions.crewFor(account);
        FactionGroups.Role role=crew==null?null:crew.members().get(account);
        return "FACTION_STATE|"+(faction==null?"NONE":faction.name())+
            "|"+(crew==null?"NONE":crew.id())+"|"+(role==null?"NONE":role.name());
    }
    private void factionStateTo(ArenaSystems.Player actor,Peer peer){
        peer.send(factionPacket(actor.accountKey));
    }
    private void roleStateTo(Peer peer){
        if(!peer.actorRole)return;
        String state;
        synchronized(match){
            String selected=match.selectedRoleId(peer.id);
            state="ROLE_STATE|"+(selected==null?"-":selected)+"|"+match.skitterCooldownMs(peer.id);
        }
        peer.send(state);
    }
    private static String selfPacket(ArenaSystems.Player p,boolean cityFloors){
        CityTraversal.Pose pose=p.walkingPose();
        return "SELF|"+p.hp+"|"+p.sanity+"|"+p.cash+"|"+p.scrap+"|"+p.medkits+
            "|"+p.pistolReserve+"|"+p.shellReserve+"|"+p.pistolClip+"|"+p.shellClip+
            "|"+(p.dead?1:0)+"|"+p.frags+"|"+pose.x()+"|"+pose.y()+"|"+p.angle+"|"+p.visibility+
            walkingSuffix(pose,cityFloors);
    }
    private void sendRoster(Peer peer){
        for(ArenaSystems.Player other:match.roster())if(other.id!=peer.id)
            peer.send(peerPackets(other).forPeer(peer));
    }
    private void sendWorld(Peer peer){
        sendRoster(peer);
        for(var bot:ai.views())peer.send(aiPacket(bot));
        for(int i=0;i<match.arsenal.loot.size();i++)
            if(match.arsenal.loot.get(i).taken)peer.send("ARS_PICKED|"+i);
        for(int i=0;i<match.world.pickups.size();i++)
            if(match.world.pickups.get(i).taken)peer.send("PICKUP|"+i);
        for(int i=0;i<match.world.npcs.size();i++){
            World.Npc n=match.world.npcs.get(i);
            peer.send("NPC_RANK|"+i+"|"+CharacterProgression.monsterLevel(
                match.world.seed,n)+"|"+n.kind);
        }
        for(Vehicles.State car:match.vehicles.states()){
            peer.send(carPacket(car));peer.send(cargoTruckPacket(car));
        }
        for(CargoHaulage.Site yard:match.cargo.sites())peer.send(cargoYardPacket(yard));
        peer.send(cargoDropIdsPacket());
        for(CargoHaulage.Drop drop:match.cargo.drops())peer.send(cargoDropPacket(drop));
        for(int i=0;i<match.world.devices.size();i++){
            World.Device d=match.world.devices.get(i);
            peer.send("DEVICE|"+i+"|"+d.kind+"|"+d.x+"|"+d.y+"|"+d.hp);
        }
        ArenaSystems.Player listener=match.player(peer.id);
        if(listener!=null)
            peer.send(GpuMachineWire.encode(GpuMachineWire.nearby(
                match.world.devices,listener.x,listener.y)));
        for(ThrownDeployables.View f:match.thrown.views())
            peer.send("FIELD|"+f.id()+"|"+f.blueprint()+"|"+f.x()+"|"+f.y()+"|"+
                f.z()+"|"+f.hp()+"|"+f.remainingMs()+"|"+(f.flying()?1:0));
    }
    private void verifyCityScene(Socket socket,BufferedReader in,PrintWriter out)throws IOException{
        if(cityScene==null)return;
        socket.setSoTimeout(CitySceneWire.ACK_TIMEOUT_MS);
        out.println(citySceneOffer);
        if(out.checkError()||!CitySceneWire.ack(cityScene.revision()).equals(
                hbnet.Lines.read(in,CitySceneWire.ACK_LIMIT)))
            throw new IOException("Client did not accept the exact selected-city scene");
        socket.setSoTimeout(30000);
    }
    private void serve(Socket socket){
        Peer peer=new Peer();peer.id=id();peer.socket=socket;
        peer.connectionWorker=Thread.currentThread();
        boolean joined=false;
        try(socket;
            BufferedReader in=new BufferedReader(new InputStreamReader(socket.getInputStream()));
            PrintWriter out=new PrintWriter(new OutputStreamWriter(socket.getOutputStream()),true)){
            socket.setSoTimeout(30000);
            if(secureTransport==null&&!hbnet.Hbnet.trustedLan(socket.getInetAddress()))return;
            String signer=secureTransport==null?null:secureTransport.admit(socket,"malefic-veil");
            socket.setSoTimeout(30000); // TLS admission uses a shorter handshake deadline.
            String transportAccount=signer==null?null:"acct_"+signer;
            if(transportAccount!=null&&moderation!=null&&!moderation.permitted(transportAccount))return;
            verifyCityScene(socket,in,out);
            peer.out=out;
            peer.outbound=new LanOutbox(out,socket);
            ArenaSystems.Player actor=match.join(peer.id);
            joined=true;
            if(transportAccount!=null){
                if(!match.assignAccount(peer.id,transportAccount))return;
                peer.authenticated=true;
            }
            match.beginLoading(peer.id);
            CityLayout.Version layout=match.world.city.version();
            String protocol=cityScene!=null?"5|"+layout.id()+"|"+cityScene.revision():
                layout==CityLayout.Version.LEGACY?"3":"4|"+layout.id();
            peer.send("WELCOME|"+peer.id+"|"+match.world.seed+"|"+protocol);
            if(transportAccount!=null)peer.send("AUTH_OK|"+transportAccount);
            peer.send("SERVER_MODE|"+(match.hardcore?"HARDCORE":"NORMAL"));
            peer.send(weatherPacket());
            // Snapshot is captured from this host's validated, persisted world.
            // Each joining client receives a complete revision-checked document.
            for(String waterFrame:HostWaterWire.lines(authoredWater.snapshot().document()))
                peer.send(waterFrame);
            connections.put(peer.id,peer);
            sendWorld(peer);peer.send(selfPacket(actor,peer.cityFloors));syncResources(peer,actor);
            for(var c:loot.containers())
                peer.send("SCAVENGE_NODE|"+c.id()+"|"+c.source()+"|"+c.x()+"|"+c.y()+"|"+loot.looted(c.id()));
            for(var g:loot.ground(System.currentTimeMillis()))
                peer.send("GROUND_ITEM|"+g.id()+"|"+g.x()+"|"+g.y()+"|"+g.item()+"|"+g.quantity()+"|"+g.expiresAtMs());
            peer.send(progressionPacket(actor));peer.send(inventoryPacket(actor));
            peer.send(campStockPacket(actor.id));
            peer.send(ArsenalWire.state(match.arsenal.view(actor.id),match.time()));
            factionStateTo(actor,peer);
            broadcastPlayer(actor);
            String line;
            while((line=hbnet.Lines.read(in,4096))!=null){
                if(peer.outbound.finishing())continue;
                if(line.length()>256)break;
                long nowNanos=System.nanoTime();
                if(nowNanos-peer.commandWindow>1_000_000_000L){
                    peer.commandWindow=nowNanos;peer.commands=0;
                }
                if(++peer.commands>120){audit("rate_limit id="+peer.id);break;}
                String[] s=line.split("\\|");
                try{
                    boolean changed=false;
                    if(moderation!=null&&!peer.authenticated&&!"AUTH".equals(s[0])){
                        peer.send("AUTH_DENIED|REQUIRED");return;
                    }
                    // A persistent player may not evade hard faction alliances by
                    // omitting selection and fighting as an "unaligned" account.
                    if(moderation!=null&&peer.authenticated&&
                       match.factions.faction(match.player(peer.id).accountKey)==null&&
                       Set.of("FIRE","ABILITY","PICKUP","MEDKIT","RELOAD","BUILD",
                           "RIDE","DRIVE","CARGO_LOAD","CARGO_RECOVER","CARGO_UNLOAD","CARGO_LAYDOWN_TAKE",
                           "STOCK_PUT","STOCK_TAKE","FACTION_PRODUCE","REFUEL_STEAM","CHARGE_GENERATOR","AUTOMATION_ROUTE","AUTOMATION_QUEUE","CRAFT_HAND","CRAFT_FIRE","CRAFT_BENCH",
                           "HARVEST","SCAVENGE","CONSUME","DROP_ITEM","GET_DROP","TRADE_ITEM",
                           "ARS_FIRE","ARS_SELECT","ARS_RELOAD","ARS_PICKUP","ARS_CRAFT",
                           "ARS_UPGRADE").contains(s[0])){
                        peer.send("FACTION_RESULT|REQUIRED");continue;
                    }
                    switch(s[0]){
                        case "AUTH" -> {
                            if(secureTransport!=null){peer.send("AUTH_DENIED|ACCESS");return;}
                            if(s.length!=2)continue;
                            String account;
                            try{account=PlayerIdentity.account(s[1]);}
                            catch(IllegalArgumentException invalid){peer.send("AUTH_DENIED|INVALID");break;}
                            if(moderation!=null&&!moderation.permitted(account)){
                                peer.send("AUTH_DENIED|ACCESS");audit("access_denied account="+account);
                                return;
                            }
                            if(match.assignAccount(peer.id,account)){
                                peer.authenticated=true;
                                peer.send("AUTH_OK|"+account);
                                factionStateTo(match.player(peer.id),peer);
                                audit("login id="+peer.id+" account="+account);
                            }else if(moderation==null){
                                // Local multi-client smoke tests can share a machine's stored key.
                                // The second session stays an unowned guest; never duplicate an account.
                                peer.send("AUTH_GUEST|DUPLICATE");
                            }else{peer.send("AUTH_DENIED|DUPLICATE");return;}
                        }
                        case "FACTION_JOIN" -> {
                            if(s.length!=2||!peer.authenticated)continue;
                            CharacterRoster.Faction selected;
                            try{selected=CharacterRoster.Faction.valueOf(s[1]);}
                            catch(IllegalArgumentException invalid){
                                peer.send("FACTION_RESULT|INVALID");continue;
                            }
                            boolean ok=match.enrollFaction(peer.id,selected);
                            peer.send("FACTION_RESULT|"+(ok?"OK":"LOCKED"));
                            factionStateTo(match.player(peer.id),peer);
                            if(ok&&dataDirectory!=null)saveAll();
                            changed=ok;
                        }
                        case "CREW_CREATE" -> {
                            if(s.length!=2||!peer.authenticated)continue;
                            ArenaSystems.Player requester=match.player(peer.id);
                            FactionGroups.Crew made=match.factions.create(requester.accountKey,s[1]);
                            peer.send("CREW_RESULT|CREATE|"+(made==null?"REJECTED":made.id()));
                            factionStateTo(requester,peer);
                            if(made!=null&&dataDirectory!=null)saveAll();
                        }
                        case "CREW_INVITE" -> {
                            if(s.length!=2||!peer.authenticated)continue;
                            int recipientId=Integer.parseInt(s[1]);
                            ArenaSystems.Player issuer=match.player(peer.id);
                            ArenaSystems.Player recipient=match.player(recipientId);
                            boolean ok=recipient!=null&&match.factions.invite(
                                issuer.accountKey,recipient.accountKey,System.currentTimeMillis());
                            peer.send("CREW_RESULT|INVITE|"+(ok?"OK":"REJECTED"));
                            Peer invited=connections.get(recipientId);
                            if(ok&&invited!=null)
                                invited.send("CREW_INVITE|"+match.factions.crewId(issuer.accountKey));
                        }
                        case "CREW_ACCEPT" -> {
                            if(s.length!=1||!peer.authenticated)continue;
                            ArenaSystems.Player requester=match.player(peer.id);
                            boolean ok=match.factions.accept(requester.accountKey,System.currentTimeMillis());
                            peer.send("CREW_RESULT|ACCEPT|"+(ok?"OK":"REJECTED"));
                            factionStateTo(requester,peer);
                            if(ok&&dataDirectory!=null)saveAll();
                        }
                        case "CREW_LEAVE" -> {
                            if(s.length!=1||!peer.authenticated)continue;
                            ArenaSystems.Player requester=match.player(peer.id);
                            boolean ok=match.factions.remove(requester.accountKey,requester.accountKey);
                            peer.send("CREW_RESULT|LEAVE|"+(ok?"OK":"REJECTED"));
                            factionStateTo(requester,peer);
                            if(ok&&dataDirectory!=null)saveAll();
                        }
                        case "CREW_PROMOTE" -> {
                            if(s.length!=2||!peer.authenticated)continue;
                            ArenaSystems.Player requester=match.player(peer.id);
                            ArenaSystems.Player recipient=match.player(Integer.parseInt(s[1]));
                            boolean ok=recipient!=null&&match.factions.promote(
                                requester.accountKey,recipient.accountKey);
                            peer.send("CREW_RESULT|PROMOTE|"+(ok?"OK":"REJECTED"));
                            factionStateTo(requester,peer);
                            Peer promoted=recipient==null?null:connections.get(recipient.id);
                            if(ok&&promoted!=null)factionStateTo(recipient,promoted);
                            if(ok&&dataDirectory!=null)saveAll();
                        }
                        case "CREW_KICK" -> {
                            if(s.length!=2||!peer.authenticated)continue;
                            ArenaSystems.Player requester=match.player(peer.id);
                            ArenaSystems.Player recipient=match.player(Integer.parseInt(s[1]));
                            boolean ok=recipient!=null&&match.factions.remove(
                                requester.accountKey,recipient.accountKey);
                            peer.send("CREW_RESULT|KICK|"+(ok?"OK":"REJECTED"));
                            Peer removed=recipient==null?null:connections.get(recipient.id);
                            if(ok&&removed!=null)factionStateTo(recipient,removed);
                            if(ok&&dataDirectory!=null)saveAll();
                        }
                        case "CREW_TRANSFER" -> {
                            if(s.length!=2||!peer.authenticated)continue;
                            ArenaSystems.Player requester=match.player(peer.id);
                            ArenaSystems.Player recipient=match.player(Integer.parseInt(s[1]));
                            boolean ok=recipient!=null&&match.factions.transfer(
                                requester.accountKey,recipient.accountKey);
                            peer.send("CREW_RESULT|TRANSFER|"+(ok?"OK":"REJECTED"));
                            factionStateTo(requester,peer);
                            if(ok&&dataDirectory!=null)saveAll();
                        }
                        case "CREW_DISBAND" -> {
                            if(s.length!=1||!peer.authenticated)continue;
                            ArenaSystems.Player requester=match.player(peer.id);
                            boolean ok=match.factions.disband(requester.accountKey);
                            peer.send("CREW_RESULT|DISBAND|"+(ok?"OK":"REJECTED"));
                            factionStateTo(requester,peer);
                            if(ok&&dataDirectory!=null)saveAll();
                        }
                        case "SCENE_READY" -> {
                            if(cityScene==null){
                                if(s.length!=1)continue;
                            }else if(!CitySceneWire.ready(cityScene.revision()).equals(line))return;
                            boolean admitted=match.sceneReady(peer.id);
                            peer.send("SCENE_READY_RESULT|"+(admitted?"OK":"IGNORED"));
                        }
                        case "HARVEST" -> {
                            if(s.length!=2)continue;
                            ArenaSystems.Player p=match.player(peer.id);
                            int nodeId=Integer.parseInt(s[1]);
                            var outcome=match.harvest(peer.id,nodeId);
                            peer.send("HARVEST_RESULT|"+nodeId+"|"+outcome.reason());
                            if(outcome.accepted()){
                                peer.send(inventoryPacket(p));
                                peer.send(progressionPacket(p));
                                var node=outcome.node();
                                for(Peer observer:connections.values()){
                                    ArenaSystems.Player other=match.player(observer.id);
                                    if(other!=null&&Math.hypot(other.x-harvesting.nodeX(node),
                                        other.y-harvesting.nodeY(node))<65)
                                        observer.send("RESOURCE_NODE|"+node.id()+"|"+
                                            harvesting.nodeX(node)+"|"+harvesting.nodeY(node)+"|"+
                                            node.type()+"|"+node.remaining()+"|"+node.capacity());
                                }
                            }
                        }
                        case "SCAVENGE" -> {
                            if(s.length!=2)continue;
                            var p=match.player(peer.id);
                            int id=Integer.parseInt(s[1]);
                            boolean ok=match.scavenge(peer.id,id);
                            peer.send("SCAVENGE_RESULT|"+id+"|"+(ok?"OK":"DENIED"));
                            if(ok){
                                peer.send(inventoryPacket(p));
                                broadcast("SCAVENGE_TAKEN|"+id,-1);
                            }
                        }
                        case "CONSUME" -> {
                            if(s.length!=2||s[1].length()>32)continue;
                            SurvivalCrafting.Item item=SurvivalCrafting.Item.valueOf(s[1]);
                            boolean ok=match.consumeSurvival(peer.id,item);
                            peer.send("CONSUME_RESULT|"+item+"|"+(ok?"OK":"DENIED"));
                            if(ok){
                                ArenaSystems.Player consumer=match.player(peer.id);
                                peer.send(inventoryPacket(consumer));
                                peer.send(progressionPacket(consumer));
                            }
                            changed=ok;
                        }
                        case "DROP_ITEM" -> {
                            if(s.length!=3)continue;
                            var p=match.player(peer.id);
                            var item=SurvivalCrafting.Item.valueOf(s[1]);
                            boolean ok=p!=null&&!p.dead&&p.onGround()&&loot.drop(p.survival,item,
                                Integer.parseInt(s[2]),p.x,p.y,System.currentTimeMillis());
                            peer.send("DROP_RESULT|"+(ok?"OK":"DENIED"));
                            if(ok){
                                peer.send(inventoryPacket(p));
                                for(var g:loot.ground(System.currentTimeMillis()))
                                    broadcast("GROUND_ITEM|"+g.id()+"|"+g.x()+"|"+g.y()+"|"+
                                        g.item()+"|"+g.quantity()+"|"+g.expiresAtMs(),-1);
                            }
                        }
                        case "GET_DROP" -> {
                            if(s.length!=2)continue;
                            var p=match.player(peer.id);
                            long id=Long.parseLong(s[1]);
                            boolean ok=p!=null&&!p.dead&&p.onGround()&&loot.pickup(id,p.survival,
                                p.x,p.y,System.currentTimeMillis());
                            peer.send("GET_DROP_RESULT|"+id+"|"+(ok?"OK":"DENIED"));
                            if(ok){peer.send(inventoryPacket(p));broadcast("GROUND_TAKEN|"+id,-1);}
                        }
                        case "TRADE_ITEM" -> {
                            if(s.length!=4)continue;
                            int to=Integer.parseInt(s[1]);
                            Peer target=connections.get(to);
                            var item=SurvivalCrafting.Item.valueOf(s[2]);
                            int quantity=Integer.parseInt(s[3]);
                            boolean accepted=target!=null&&match.tradeItem(peer.id,to,item,quantity);
                            peer.send("TRADE_RESULT|"+to+"|"+(accepted?"OK":"DENIED"));
                            if(accepted){
                                peer.send(inventoryPacket(match.player(peer.id)));
                                var receiver=match.player(to);
                                if(receiver!=null)target.send(inventoryPacket(receiver));
                                target.send("TRADE_RECEIVED|"+peer.id+"|"+item+"|"+quantity);
                            }
                        }
                        case "CITY_FLOORS" -> {
                            if(s.length!=2||!s[1].equals("1")||peer.cityFloors)continue;
                            peer.cityFloors=true;
                            peer.send("CITY_FLOORS|1");
                            changed=true;
                        }
                        case "ACTOR_STYLE" -> {
                            if(!peer.cityFloors||peer.actorStyle||!line.equals("ACTOR_STYLE|1"))continue;
                            // The acknowledgement enters the FIFO before any styled pose.
                            peer.send("ACTOR_STYLE|1");
                            peer.actorStyle=true;
                            sendRoster(peer);
                        }
                        case "ACTOR_MOTION" -> {
                            if(!peer.actorStyle||peer.actorMotion||!line.equals("ACTOR_MOTION|1"))continue;
                            peer.send("ACTOR_MOTION|1");
                            peer.actorMotion=true;
                            sendRoster(peer);
                        }
                        case "ACTOR_ROLE" -> {
                            if(!peer.actorMotion||peer.actorRole||!line.equals("ACTOR_ROLE|1"))continue;
                            // Complete legacy motion negotiation before sending the typed appearance variant.
                            peer.send("ACTOR_ROLE|1");
                            peer.actorRole=true;
                            roleStateTo(peer);
                            sendRoster(peer);
                        }
                        case "ACTOR_EQUIPMENT" -> {
                            if(!peer.actorRole||peer.actorEquipment||!line.equals("ACTOR_EQUIPMENT|1"))continue;
                            peer.send("ACTOR_EQUIPMENT|1");
                            peer.actorEquipment=true;
                            sendRoster(peer);
                        }
                        case "ROLE_SELECT" -> {
                            if(!peer.actorRole||!peer.authenticated||s.length!=2||!PlayerAppearance.isHarrower(s[1]))
                                continue;
                            String previous=match.selectedRoleId(peer.id);
                            boolean accepted=match.chooseRole(peer.id,s[1]);
                            changed=accepted&&!s[1].equals(previous);
                            if(changed&&dataDirectory!=null)saveAll();
                            roleStateTo(peer);
                            peer.send("ROLE_RESULT|"+s[1]+"|"+(accepted?"OK":"DENIED"));
                            if (changed && peer.listeningHorror)
                                peer.send("LISTEN_HORROR_COOLDOWN|" + match.listeningHorrorCooldownMs(peer.id));
                        }
                        case "FEAR_SCENT_CAP" -> {
                            if (!peer.actorRole || !peer.authenticated || peer.fearScent
                                || !line.equals("FEAR_SCENT_CAP|1")) continue;
                            peer.send("FEAR_SCENT_CAP|1");
                            peer.fearScent = true;
                        }
                        case "SKITTER" -> {
                            if(!peer.actorRole||!peer.authenticated||s.length!=2)continue;
                            long sequence=Long.parseLong(s[1]);
                            if(sequence<=peer.lastSkitter)continue;
                            peer.lastSkitter=sequence;
                            var result=match.useSelectedPrimary(peer.id);
                            var pose=result.pose();
                            var moved=result.activated()?match.player(peer.id):null;
                            if(moved!=null)peer.send(selfPacket(moved,true));
                            if(pose!=null)
                                peer.send("SKITTER_RESULT|"+sequence+"|"+result.reason()+"|"+pose.x()+"|"+pose.y()+
                                    walkingSuffix(pose,true)+"|"+result.cooldownMs());
                            if(moved!=null)broadcastPlayer(moved);
                        }
                        case "LISTEN_HORROR_CAP" -> {
                            if (!peer.actorRole || !peer.authenticated || peer.listeningHorror
                                || !line.equals("LISTEN_HORROR_CAP|1")) continue;
                            peer.send("LISTEN_HORROR_CAP|1");
                            peer.send("LISTEN_HORROR_COOLDOWN|" + match.listeningHorrorCooldownMs(peer.id));
                            peer.listeningHorror = true;
                        }
                        case "LISTEN_HORROR" -> {
                            if (!peer.listeningHorror || s.length != 2 || line.endsWith("|")) continue;
                            long sequence = Long.parseLong(s[1]);
                            if (sequence <= peer.lastListeningHorror) continue;
                            peer.lastListeningHorror = sequence;
                            var cast = match.beginListeningHorror(peer.id, sequence);
                            boolean queued = peer.outbound.sendReliable("LISTEN_HORROR_RESULT|" + sequence + "|" + cast.status().name() + "|"
                                + cast.activeMs() + "|" + cast.cooldownMs());
                            if (queued && cast.status() == ListeningHorror.Status.OK)
                                match.armListeningHorror(peer.id, sequence);
                        }
                        case "STATE" -> {
                            if(s.length!=5)continue;
                            changed=match.move(peer.id,Double.parseDouble(s[1]),
                                Double.parseDouble(s[2]),Double.parseDouble(s[3]),Integer.parseInt(s[4]),
                                peer.cityFloors);
                        }
                        case "CHOOSE" -> {
                            if(s.length!=2)continue;
                            match.choose(peer.id,Integer.parseInt(s[1]));changed=true;
                        }
                        case "ARS_FIRE" -> {
                            if(s.length!=3)continue;
                            ArsenalSystems.Shot shot=match.arsenal.fire(peer.id,
                                Integer.parseInt(s[2])!=0,Long.parseLong(s[1]));
                            peer.send("ARS_SHOT|"+shot.fired()+"|"+shot.reason()+"|"+
                                shot.damage()+"|"+shot.ammo());
                            changed=shot.fired();
                        }
                        case "ARS_SELECT" -> {
                            if(s.length!=2)continue;
                            var result=match.arsenal.select(peer.id,Integer.parseInt(s[1]));
                            peer.send("ARS_RESULT|"+result.reason());changed=result.ok();
                        }
                        case "ARS_RELOAD" -> {
                            if(s.length!=1)continue;
                            var result=match.arsenal.reload(peer.id);
                            peer.send("ARS_RESULT|"+result.reason());changed=result.ok();
                        }
                        case "ARS_RELEASE" -> match.arsenal.release(peer.id);
                        case "ARS_PICKUP" -> {
                            if(s.length!=2)continue;
                            int lootId=Integer.parseInt(s[1]);
                            var result=match.arsenal.pickup(peer.id,lootId);
                            peer.send("ARS_RESULT|"+result.reason());
                            if(result.ok()){broadcast("ARS_PICKED|"+lootId,-1);changed=true;}
                        }
                        case "ARS_CRAFT" -> {
                            if(s.length!=2)continue;
                            var result=match.arsenal.craft(peer.id,Integer.parseInt(s[1]));
                            peer.send("ARS_RESULT|"+result.reason());changed=result.ok();
                        }
                        case "ARS_UPGRADE" -> {
                            if(s.length!=1)continue;
                            var result=match.arsenal.upgrade(peer.id);
                            peer.send("ARS_RESULT|"+result.reason());changed=result.ok();
                        }
                        // Legacy ARS_FACTION never changes the server's permanent faction.
                        case "ARS_FACTION" -> {
                            if(s.length!=2)continue;
                            var result=match.arsenal.faction(peer.id,Integer.parseInt(s[1]));
                            peer.send("ARS_RESULT|"+result.reason());
                        }
                        case "FIRE" -> {
                            if(s.length!=3)continue;
                            long sequence=Long.parseLong(s[1]);
                            ArenaSystems.ShotReport shot=match.fireReport(peer.id,Integer.parseInt(s[2]),sequence);
                            peer.send("SHOT|"+shot.sequence()+"|"+shot.fired()+"|"+shot.status()+"|"+
                                shot.targetId()+"|"+shot.damage()+"|"+shot.ammo());
                            changed=shot.fired();
                        }
                        case "PICKUP" -> {
                            if(s.length!=2)continue;
                            int index=Integer.parseInt(s[1]);
                            changed=match.interactPickup(peer.id,index);
                            if(changed){
                                broadcast("PICKUP|"+index,-1);
                                ArenaSystems.Player collector=match.player(peer.id);
                                if(collector!=null)peer.send(inventoryPacket(collector));
                            }
                        }
                        case "MEDKIT" -> changed=match.useMedkit(peer.id);
                        case "RELOAD" -> {
                            if(s.length!=2)continue;
                            changed=match.reload(peer.id,Integer.parseInt(s[1]));
                        }
                        case "ABILITY" -> changed=match.ability(peer.id);
                        case "CRAFT_HAND", "CRAFT_FIRE", "CRAFT_BENCH" -> {
                            if(s.length!=2||s[1].length()>48)continue;
                            boolean crafted=s[0].equals("CRAFT_FIRE")?
                                match.craftStation(peer.id,s[1]):
                                s[0].equals("CRAFT_BENCH")?
                                match.craftWorkbench(peer.id,s[1]):match.craftHand(peer.id,s[1]);
                            peer.send("CRAFT_RESULT|"+s[1]+"|"+(crafted?"OK":"DENIED"));
                            changed=crafted;
                            if(crafted){
                                ArenaSystems.Player maker=match.player(peer.id);
                                peer.send(inventoryPacket(maker));
                                peer.send(progressionPacket(maker));
                            }
                        }
                        case "FIELD_CRAFT" -> {
                            if(s.length!=2)continue;
                            int role=Integer.parseInt(s[1]);
                            ThrownDeployables.Result result=match.thrown.craft(peer.id,role);
                            changed=result.ok();
                            peer.send("CRAFT_RESULT|field-"+role+"|"+(changed?"OK":result.reason()));
                            if(changed){
                                ArenaSystems.Player maker=match.player(peer.id);
                                peer.send(inventoryPacket(maker));
                                peer.send(progressionPacket(maker));
                            }
                        }
                        case "FIELD_THROW" -> {
                            if(s.length!=2)continue;
                            int role=Integer.parseInt(s[1]);
                            ThrownDeployables.Result result=match.thrown.throwKit(peer.id,role);
                            changed=result.ok();
                            peer.send("FIELD_THROW_RESULT|"+role+"|"+(changed?"OK":result.reason()));
                            if(changed)peer.send(inventoryPacket(match.player(peer.id)));
                        }
                        case "BUILD" -> {
                            if(s.length!=2)continue;
                            int kind=Integer.parseInt(s[1]);
                            ArenaSystems.BuildOutcome outcome=match.buildOutcome(peer.id,kind);
                            ArenaSystems.BuildReview review=outcome.review();
                            changed=outcome.built();
                            peer.send("BUILD_RESULT|"+kind+"|"+(changed?"OK":review.reason())+"|"+
                                review.cashCost()+"|"+review.suppliesCost());
                            if(changed){
                                int idx=outcome.deviceIndex();
                                World.Device d=match.world.devices.get(idx);
                                broadcast("DEVICE|"+idx+"|"+d.kind+"|"+d.x+"|"+d.y+"|"+d.hp,-1);
                                peer.send(inventoryPacket(match.player(peer.id)));
                                peer.send(campStockPacket(peer.id));
                            }
                        }
                        case "CARGO_LOAD" -> {
                            if(s.length!=3)continue;
                            int car=Integer.parseInt(s[1]),yard=Integer.parseInt(s[2]);
                            changed=match.loadTruck(peer.id,car,yard);
                            peer.send("CARGO_RESULT|LOAD|"+(changed?"OK":"REJECTED"));
                            if(changed){
                                broadcast(cargoTruckPacket(match.vehicles.state(car)),-1);
                                broadcast(cargoYardPacket(match.cargo.sites().get(yard)),-1);
                            }
                        }
                        case "AUTOMATION_QUEUE" -> {
                            if(s.length!=2||s[1].length()>80)continue;
                            changed=match.programNextAutomation(peer.id,s[1]);
                            peer.send("FACTORY_RESULT|"+(changed?
                                (s[1].equals("NONE")?"QUEUE_CANCELLED":
                                 AutomationOrders.repeating(s[1])?"REPEAT_ENABLED":
                                 "NEXT_JOB_QUEUED"):
                                "QUEUE_DENIED"));
                        }
                        case "AUTOMATION_ROUTE" -> {
                            if((s.length!=2&&s.length!=3)||
                               (s.length==3&&
                                !s[2].equals("EAST_TO_WEST")&&
                                !s[2].equals("WEST_TO_EAST")))continue;
                            boolean reverse=s.length==3&&s[2].equals("EAST_TO_WEST");
                            changed=match.programConveyor(peer.id,s[1],reverse);
                            peer.send("FACTORY_RESULT|"+(changed?
                                "CONVEYOR_PROGRAMMED":"ROUTE_DENIED"));
                        }
                        case "CHARGE_GENERATOR" -> {
                            if(s.length!=1)continue;
                            changed=match.chargeGenerator(peer.id);
                            peer.send("FACTORY_RESULT|"+(changed?"GENERATOR_CHARGED":"CHARGE_DENIED"));
                            if(changed)peer.send(campStockPacket(peer.id));
                        }
                        case "REFUEL_STEAM" -> {
                            if(s.length!=1)continue;
                            changed=match.fireSteamBoiler(peer.id);
                            peer.send("FACTORY_RESULT|"+(changed?
                                "BOILER_FUELED":"FUEL_DENIED"));
                            if(changed)peer.send(campStockPacket(peer.id));
                        }
                        case "FACTION_PRODUCE" -> {
                            if(s.length!=1&&s.length!=2)continue;
                            if(s.length==2&&s[1].length()>80)continue;
                            changed=match.startFactionBatch(peer.id,
                                s.length==2?s[1]:null);
                            peer.send("FACTORY_RESULT|"+(changed?"STARTED":"DENIED"));
                            if(changed){
                                peer.send(campStockPacket(peer.id));
                                peer.send(progressionPacket(match.player(peer.id)));
                            }
                        }
                        case "FACTORY_QUERY" -> {
                            if(s.length!=1)continue;
                            peer.send("FACTORY_RESULT|"+
                                match.factionBatchStatus(peer.id));
                        }
                        case "FACTORY_INSPECT" -> {
                            if(s.length!=1)continue;
                            peer.send("FACTORY_INSPECTION|"+
                                match.inspectFactory(peer.id).wire());
                        }
                        case "CONVEYOR_INSPECT" -> {
                            if(s.length!=1)continue;
                            peer.send("CONVEYOR_INSPECTION|"+
                                match.inspectConveyor(peer.id).wire());
                        }
                        case "PRODUCTION_OVERVIEW" -> {
                            if(s.length!=2)continue;
                            int page=Integer.parseInt(s[1]);
                            if(page<0||page>10_000)continue;
                            peer.send("PRODUCTION_OVERVIEW|"+
                                match.productionOverview(peer.id,page).wire());
                        }
                        case "STOCK_QUERY" -> {
                            if(s.length!=1)continue;
                            peer.send(campStockPacket(peer.id));
                        }
                        case "STOCK_PUT", "STOCK_TAKE" -> {
                            if(s.length!=3)continue;
                            SurvivalCrafting.Item item;
                            try{item=SurvivalCrafting.Item.valueOf(s[1]);}
                            catch(IllegalArgumentException invalid){
                                peer.send("STOCK_RESULT|INVALID_ITEM");continue;
                            }
                            int quantity=Integer.parseInt(s[2]);
                            changed=match.transferCampStock(peer.id,
                                s[0].equals("STOCK_TAKE"),item,quantity);
                            peer.send("STOCK_RESULT|"+(changed?"OK":"DENIED"));
                            peer.send(campStockPacket(peer.id));
                            if(changed)peer.send(inventoryPacket(match.player(peer.id)));
                        }
                        case "CARGO_UNLOAD" -> {
                            if(s.length!=2)continue;
                            int car=Integer.parseInt(s[1]);
                            var delivery=match.unloadTruckResult(peer.id,car);
                            changed=delivery.accepted();
                            peer.send("CARGO_RESULT|UNLOAD|"+(changed?"OK":"REJECTED"));
                            if(delivery.usedLaydown())peer.send("CARGO_LAYDOWN_RESULT|"
                                +(changed?"STORED":"FULL")+"|"+delivery.laydownLoads());
                            if(delivery.freightBayStatus()!=null)
                                peer.send("FREIGHT_BAY_RESULT|"+delivery.freightBayStatus());
                            if(changed){
                                broadcast(cargoTruckPacket(match.vehicles.state(car)),-1);
                                peer.send(inventoryPacket(match.player(peer.id)));
                                peer.send(progressionPacket(match.player(peer.id)));
                                peer.send(campStockPacket(peer.id));
                            }
                        }
                        case "CARGO_LAYDOWN_TAKE" -> {
                            if(s.length!=2)continue;
                            SurvivalCrafting.Item item=switch(s[1]){
                                case "METAL_STOCK" -> SurvivalCrafting.Item.METAL_STOCK;
                                case "MACHINE_PARTS" -> SurvivalCrafting.Item.MACHINE_PARTS;
                                default -> null;
                            };
                            var withdrawal=match.withdrawLaydownFreight(peer.id,item);
                            changed=withdrawal.status()==ArenaSystems.LaydownWithdrawalStatus.TAKEN;
                            peer.send("CARGO_LAYDOWN_TAKE_RESULT|"+withdrawal.status()+"|"
                                +(item==null?"-":item.name())+"|"+withdrawal.loads());
                            if(changed)peer.send(inventoryPacket(match.player(peer.id)));
                        }
                        case "CARGO_RECOVER" -> {
                            if(s.length!=3)continue;
                            int car=Integer.parseInt(s[1]),drop=Integer.parseInt(s[2]);
                            changed=match.recoverTruckLoad(peer.id,car,drop);
                            peer.send("CARGO_RESULT|RECOVER|"+(changed?"OK":"REJECTED"));
                            if(changed){
                                broadcast(cargoTruckPacket(match.vehicles.state(car)),-1);
                                broadcast("CARGO_DROP_TAKEN|"+drop,-1);
                            }
                        }
                        case "RIDE" -> {
                            if(s.length!=2)continue;
                            int index=Integer.parseInt(s[1]);
                            changed=match.enterVehicle(peer.id,index);
                            peer.send("RIDE_RESULT|"+(changed?"OK":"REJECTED"));
                        }
                        case "EXIT" -> {
                            if(s.length!=1)continue;
                            changed=match.exitVehicle(peer.id);
                            peer.send("RIDE_RESULT|"+(changed?"EXITED":"REJECTED"));
                        }
                        case "DRIVE" -> {
                            if(s.length!=3)continue;
                            changed=match.driveVehicle(peer.id,
                                Double.parseDouble(s[1]),Double.parseDouble(s[2]));
                        }
                        case "SECTOR" -> {
                            // Explicitly a macro-blueprint query: no player teleport or game mutation.
                            if(s.length!=3)continue;
                            int sx=Integer.parseInt(s[1]),sy=Integer.parseInt(s[2]);
                            if(sx<0||sy<0||sx>=ContinentSectors.COUNT||sy>=ContinentSectors.COUNT){
                                peer.send("SECTOR_DENIED|BOUNDS");continue;
                            }
                            ContinentSectors.Sector sector=continentSectors.sector(new ContinentSectors.Key(sx,sy));
                            peer.send("SECTOR_BEGIN|"+sx+"|"+sy+"|"+sector.parcels().size()+"|"+
                                sector.playerSpawns().size()+"|"+sector.npcSpawns().size());
                            for(ContinentSectors.Parcel cell:sector.parcels())
                                peer.send("PARCEL|"+cell.x()+"|"+cell.y()+"|"+cell.biome()+"|"+
                                    cell.elevation()+"|"+(int)cell.city()+"|"+(cell.road()?1:0)+"|"+
                                    (cell.worldOwned()?1:0)+"|"+(cell.buildable()?1:0));
                            for(var spawn:sector.playerSpawns())
                                peer.send("CONTINENT_SPAWN|"+spawn.id()+"|"+spawn.x()+"|"+spawn.y()+"|"+
                                    spawn.kind()+"|"+(int)spawn.city());
                            for(var npc:sector.npcSpawns())
                                peer.send("CONTINENT_ENCOUNTER|"+npc.id()+"|"+npc.x()+"|"+npc.y()+"|"+
                                    npc.kind()+"|"+npc.groupSize());
                            peer.send("SECTOR_END|"+sx+"|"+sy);
                        }
                        case "PING" -> {
                            if(s.length!=2)continue;
                            long nonce=Long.parseLong(s[1]);
                            if(nonce>0)peer.send("PONG|"+nonce);
                        }
                        case "RESPAWN" -> {
                            if(s.length!=2)continue;
                            int index=Integer.parseInt(s[1]);
                            changed=match.respawn(peer.id,index);
                            peer.send("RESPAWN_RESULT|"+index+"|"+(changed?"OK":
                                match.respawnRemainingMs(peer.id)>0?"WAIT":"REJECTED"));
                        }
                        default -> { }
                    }
                    if(changed){
                        ArenaSystems.Player updated=match.player(peer.id);
                        if(updated!=null){
                            peer.send(selfPacket(updated,peer.cityFloors));
                            broadcastPlayer(updated);
                        }
                    }
                }catch(IllegalArgumentException ignored){/* malformed client command rejected */}
            }
        }catch(IOException ignored){
        }finally{
            if(peer.outbound!=null)peer.outbound.close();
            if(peer.authenticated) audit("logout id="+peer.id);
            if(joined){
                connections.remove(peer.id);
                match.leave(peer.id);
                broadcast("LEFT|"+peer.id,-1);
            }
        }
    }
    private void audit(String event){
        if(moderation!=null)try{moderation.audit(event);}
        catch(IOException ex){System.err.println("Audit write failed: "+ex);}
    }
    public int port(){return listener.getLocalPort();}
    public String citySceneRevision(){return cityScene==null?null:cityScene.revision();}
    public String status(){
        return "mode="+(match.hardcore?"HARDCORE":"NORMAL")+
            " uptime="+((System.currentTimeMillis()-startup)/1000)+"s"+
            " peers="+connections.size()+" structures="+match.world.devices.size()+
            " cars="+match.vehicles.states().size()+" npcs="+match.world.npcs.size()+
            " persistent="+(dataDirectory!=null);
    }
    public List<String> connectedPlayers(){
        List<String> out=new ArrayList<>();
        for(Peer p:connections.values()){
            ArenaSystems.Player actor=match.player(p.id);
            if(actor!=null)out.add("id="+p.id+" account="+actor.accountKey+" hp="+actor.hp);
        }
        Collections.sort(out);return out;
    }
    public boolean kick(int id){
        Peer p=connections.get(id);
        if(p==null)return false;
        audit("kick id="+id);
        if(p.authenticated){
            p.outbound.finish(HostDisconnect.KICKED);
            p.outbound.awaitTerminal(LanOutbox.terminalDeadline());
        }else p.outbound.close();
        return true;
    }
    public boolean ban(String account)throws IOException{
        if(moderation==null)return false;
        boolean result=moderation.ban(account);
        if(result){
            audit("ban account="+account);
            for(Peer p:connections.values()){
                ArenaSystems.Player player=match.player(p.id);
                if(player!=null&&account.equals(player.accountKey))kick(p.id);
            }
        }
        return result;
    }
    public boolean unban(String account)throws IOException{
        if(moderation==null)return false;
        boolean result=moderation.unban(account);
        if(result)audit("unban account="+account);
        return result;
    }
    private synchronized void saveAll()throws IOException{
        if(!running)throw new IOException("Host is closed");
        writeSaveFiles();
    }
    /** Caller holds the host monitor, including for the final save before releasing the lease. */
    private void writeSaveFiles()throws IOException{
        if(dataDirectory==null)throw new IOException("In-memory LAN match has no save directory");
        HostCheckpoint.save(match,dataDirectory);
    }
    public void saveNow()throws IOException{
        saveAll();audit("manual_save");
    }
    @Override public synchronized void close()throws IOException{
        if(!running)return;
        running=false;
        ticks.shutdown();
        try(worldHostLease){
            IOException listenerFailure=null;
            try{listener.close();}catch(IOException failure){listenerFailure=failure;}
            try{
                var peers=List.copyOf(connections.values());
                long deadline=LanOutbox.terminalDeadline();
                for(Peer p:peers){
                    if(p.authenticated)p.outbound.finish(HostDisconnect.SHUTDOWN);
                    else p.outbound.close();
                }
                for(Peer p:peers)if(p.outbound.finishing())p.outbound.awaitTerminal(deadline);
                for(Socket s:transports)try{s.close();}catch(IOException ignored){}
                saves.shutdownNow();workers.shutdownNow();
                synchronized(weather){weather.close();}
                if(dataDirectory!=null){
                    writeSaveFiles();
                    audit("manual_save");
                }
            }catch(IOException|RuntimeException|Error failure){
                if(listenerFailure!=null)failure.addSuppressed(listenerFailure);
                throw failure;
            }
            if(listenerFailure!=null)throw listenerFailure;
        }
    }
    public static void main(String[] args)throws Exception{
        DesktopDiagnostics.install("dedicated-host");
        DesktopDiagnostics.note("HOST_CONFIGURING");
        boolean hardcore=Boolean.getBoolean("veil.hardcore");
        List<String> positional=new ArrayList<>(),aiOptions=new ArrayList<>();
        for(String arg:args){
            if("--hardcore".equals(arg))hardcore=true;
            else if(arg.startsWith("--ai-"))aiOptions.add(arg);
            else if(arg.startsWith("--"))throw new IllegalArgumentException("Unknown host option "+arg);
            else positional.add(arg);
        }
        int port=positional.size()>0?Integer.parseInt(positional.get(0)):7777;
        long seed=positional.size()>1?Long.parseLong(positional.get(1)):20261020L;
        Path root=positional.size()>2?Path.of(positional.get(2)):Path.of("server-data");
        if(positional.size()>3)throw new IllegalArgumentException("Expected port seed save-path [--hardcore]");
        HostAiSettings.Rules hostAI=aiOptions.isEmpty()?
            HostAiSettings.fromProperties():HostAiSettings.fromOptions(aiOptions);
        String secureRoot=System.getProperty("veil.secure");
        LanServer host=new LanServer(port,seed,root,hardcore,hostAI,secureRoot==null?null:hbnet.Hbnet.Server.load(Path.of(secureRoot)));
        DesktopDiagnostics.note("HOST_LISTENING");
        Runtime.getRuntime().addShutdownHook(new Thread(()->{
            try{host.close();}catch(IOException e){System.err.println("Shutdown save failed: "+e);}
        },"Veil-server-shutdown"));
        System.out.println("Malefic Veil private dedicated host ready. Inspect local configuration privately; endpoints and storage paths are hidden.");
        System.out.println("Host AI: --ai-count=6 --ai-mode=SINGLE_FACTION --ai-team=3 --ai-level=5");
        System.out.println("Or --ai-count=5 --ai-mode=BALANCED; group size is always 3.");
        System.out.println("Commands: status, players, ai, weather [PRESET|auto], save, kick ID,"+
            " ban ACCOUNT, unban ACCOUNT, allow ACCOUNT, deny ACCOUNT, allowlist on/off, shutdown");
        BufferedReader console=new BufferedReader(new InputStreamReader(System.in));
        String line;
        while((line=console.readLine())!=null){
            try{
                String[] input=line.trim().split("\\s+");
                if(input.length==0)continue;
                String result=switch(input[0].toLowerCase(Locale.ROOT)){
                    case "status" -> host.status();
                    case "players" -> String.join("\\n",host.connectedPlayers());
                    case "ai" -> host.aiStatus();
                    case "weather" -> {
                        if(input.length==1)yield host.weatherStatus();
                        if(input.length!=2)yield "Use weather [CLEAR|RAIN|SNOW|...|auto]";
                        if(input[1].equalsIgnoreCase("auto"))yield host.resumeAutoWeather();
                        yield host.setWeatherPreset(input[1].toUpperCase(Locale.ROOT));
                    }
                    case "save" -> {host.saveNow();yield "Saved and verified";}
                    case "kick" -> input.length==2&&host.kick(Integer.parseInt(input[1]))?"Kicked":"Unknown player";
                    case "ban" -> input.length==2&&host.ban(input[1])?"Banned":"Invalid/duplicate account";
                    case "unban" -> input.length==2&&host.unban(input[1])?"Unbanned":"Unknown account";
                    case "allow" -> input.length==2&&host.moderation.allow(input[1])?"Allowed":"Invalid/duplicate account";
                    case "deny" -> input.length==2&&host.moderation.deny(input[1])?"Removed":"Unknown account";
                    case "allowlist" -> {
                        if(input.length==2&&(input[1].equals("on")||input[1].equals("off"))){
                            host.moderation.setAllowlist(input[1].equals("on"));
                        }
                        yield "Allowlist "+(host.moderation.allowlistEnabled()?"ON":"OFF");
                    }
                    case "shutdown" -> {host.close();yield "Stopped"; }
                    default -> "Unknown command";
                };
                System.out.println(result);
                if(!host.running)break;
            }catch(Exception e){System.err.println("Admin command rejected (NET-ADMIN)");}
        }
        if(host.running)new CountDownLatch(1).await(); // no console under systemd; shutdown hook owns save
    }
}
