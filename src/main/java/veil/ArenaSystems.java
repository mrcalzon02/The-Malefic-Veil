package veil;

import java.util.*;
import java.io.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Host-owned arena state. All mutations are serialized by synchronized methods.
 * Millisecond game clock is explicitly advanced by host tick, so tests are deterministic.
 */
public final class ArenaSystems {
    private static final long RESPAWN_DELAY_MS=1200;
    private static final long STATION_REVIVE_DELAY_MS=3000;
    private static final int BLOCKED_SPAWN_SCORE=1000;
    public final World world;
    public final Vehicles vehicles;
    public final CargoHaulage cargo;
    public final ArsenalSystems arsenal;
    final CityLootEconomy cityLoot;
    private WorldHarvesting wilderness;
    public final ThrownDeployables thrown;
    public final boolean hardcore;
    public final FactionGroups factions=new FactionGroups();
    public final RaidProtection raidProtection=new RaidProtection(Long.getLong("veil.offlineGraceMinutes",30L));
    private final Map<Integer,Player> players=new LinkedHashMap<>();
    private final Map<String,Profile> accountProfiles=new LinkedHashMap<>();
    /** Death ticks are meaningful only within this running simulation. */
    private final Map<String,Long> disconnectedDeathTicks=new HashMap<>();
    private final Map<String,CharacterProgression.Snapshot> accountSkills=new LinkedHashMap<>();
    private final Map<String,SurvivalCrafting.Status> accountSurvival=new LinkedHashMap<>();
    private final Map<String,SelectedRole> accountRoles=new LinkedHashMap<>();
    private final Map<String,ListeningCast> listeningCasts = new HashMap<>();
    private static final class ListeningCast {
        final int playerId;
        final long sequence;
        long startedAt, nextPulseAt;
        boolean armed, cancelled;

        ListeningCast(int playerId, long sequence, long now) {
            this.playerId = playerId;
            this.sequence = sequence;
            startedAt = nextPulseAt = now;
        }
    }
    private static final double WALK_SWEEP_METRES=.09,SKITTER_METRES=3;
    private static final long SKITTER_COOLDOWN_MS=20_000;
    private record SelectedRole(String roleId,long readyAt){}
    record RoleProfile(String roleId,long cooldownMs){}
    // One bounded permanent-loss receipt per authenticated account. This is an
    // inventory-migration audit, NOT an item-instance escrow or retrieval key.
    private final Map<String,DeathLossAudit> deathLossAudits=new LinkedHashMap<>();
    /** Permanent-loss audit of the latest death. IDs are evidence, not recoverable escrow. */
    public record DeathLossAudit(String eventId,long sequence,String inventoryFingerprint,
        Map<Integer,String> lostWeaponInstances){
        public DeathLossAudit{lostWeaponInstances=Map.copyOf(lostWeaponInstances);}
        public DeathLossAudit(String eventId,long sequence,String inventoryFingerprint){
            this(eventId,sequence,inventoryFingerprint,Map.of());
        }
    }
    public static boolean validDeathLossAudit(DeathLossAudit record){
        return record!=null&&record.sequence()>0&&record.sequence()<Long.MAX_VALUE&&
            record.eventId()!=null&&record.eventId().matches(
                "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")&&
            record.inventoryFingerprint()!=null&&record.inventoryFingerprint().matches("[0-9a-f]{64}")&&
            record.lostWeaponInstances()!=null&&record.lostWeaponInstances().size()<=32&&
            record.lostWeaponInstances().entrySet().stream().allMatch(e->
                e.getKey()!=null&&e.getKey()>=0&&e.getKey()<32&&
                e.getValue()!=null&&e.getValue().matches(
                    "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))&&
            new HashSet<>(record.lostWeaponInstances().values()).size()==
                record.lostWeaponInstances().size();
    }
    public synchronized Map<String,DeathLossAudit> deathLossSnapshot(){
        return Collections.unmodifiableMap(new TreeMap<>(deathLossAudits));
    }
    public synchronized DeathLossAudit lastDeathLoss(String account){
        return deathLossAudits.get(account);
    }
    /** Restore only before sessions join, from a validated host account ledger. */
    public synchronized void restoreDeathLossAudits(Map<String,DeathLossAudit> records){
        if(!players.isEmpty())throw new IllegalStateException("Live death journal restore forbidden");
        Map<String,DeathLossAudit> checked=new TreeMap<>();
        for(var entry:records.entrySet()){
            if(!entry.getKey().matches("acct_[a-f0-9]{64}")||
                !validDeathLossAudit(entry.getValue()))
                throw new IllegalArgumentException("Invalid death loss audit");
            checked.put(entry.getKey(),entry.getValue());
        }
        deathLossAudits.clear();deathLossAudits.putAll(checked);
    }
    private final java.security.SecureRandom respawnRandom=new java.security.SecureRandom();
    /** Last bounded host simulation interval. Real dedicated servers tick at
     * 100ms, while deterministic tests may advance in 1-1000ms increments.
     * Inspections must not promise power at a lower threshold than execution.
     * Transient diagnostics only; never persisted as a machine resource. */
    private long lastUtilityTickMs=100;
    /** Persistent host-owned account snapshot, excluding transient socket/vehicle ownership. */
    public record Profile(int hp,int sanity,int cash,int scrap,int medkits,int pistolReserve,
        int shellReserve,int pistolClip,int shellClip,int classId,int frags,boolean dead,
        double x,double y,double angle){}
    private static Profile savePlayer(Player p){
        return new Profile(p.hp,p.sanity,p.cash,p.scrap,p.medkits,p.pistolReserve,
            p.shellReserve,p.pistolClip,p.shellClip,p.classId,p.frags,p.dead,
            p.onGround()?p.x:p.groundX,p.onGround()?p.y:p.groundY,p.angle);
    }
    public static boolean validProfile(Profile p){
        return p!=null&&p.hp>=0&&p.hp<=100&&p.sanity>=0&&p.sanity<=100&&
            p.cash>=0&&p.cash<=1_000_000_000&&p.scrap>=0&&p.scrap<=1_000_000_000&&
            p.medkits>=0&&p.medkits<=100_000&&p.pistolReserve>=0&&p.pistolReserve<=1_000_000&&
            p.shellReserve>=0&&p.shellReserve<=1_000_000&&p.pistolClip>=0&&p.pistolClip<=12&&
            p.shellClip>=0&&p.shellClip<=6&&p.classId>=0&&p.classId<4&&
            p.frags>=0&&p.frags<=1_000_000_000&&Double.isFinite(p.x)&&
            Double.isFinite(p.y)&&Double.isFinite(p.angle);
    }
    private void applyProfile(Player p,Profile profile){
        if(!validProfile(profile))throw new IllegalStateException("Invalid profile");
        p.hp=profile.hp();p.sanity=profile.sanity();p.cash=profile.cash();
        p.scrap=profile.scrap();p.medkits=profile.medkits();
        p.pistolReserve=profile.pistolReserve();p.shellReserve=profile.shellReserve();
        p.pistolClip=profile.pistolClip();p.shellClip=profile.shellClip();
        p.classId=profile.classId();p.frags=profile.frags();
        p.dead=profile.dead();
        Long previousDeath=disconnectedDeathTicks.remove(p.accountKey);
        // The durable profile has no trusted death time. After a host restart,
        // start the usual bounded waits at the first authenticated downed rejoin.
        p.respawnAt=p.dead?(previousDeath==null?clock:previousDeath):clock-RESPAWN_DELAY_MS;
        if(free(profile.x(),profile.y())){
            p.x=profile.x();p.y=profile.y();p.angle=profile.angle();
        }else{
            double[] arrival=clearArrival();
            p.x=arrival[0];p.y=arrival[1];
        }
        p.resetWalkingPose();
        p.moveAt=clock;refreshVisibility(p);
    }
    /** Bound, validated physical inventory and bodily needs for authenticated
     * accounts. Transient guests are never serialized into persistent slots. */
    public synchronized Map<String,SurvivalCrafting.Status> survivalSnapshot(){
        Map<String,SurvivalCrafting.Status> out=new TreeMap<>(accountSurvival);
        for(Player p:players.values())if(p.accountKey.startsWith("acct_"))
            out.put(p.accountKey,p.survival.status());
        return Collections.unmodifiableMap(out);
    }
    public synchronized void restoreSurvival(Map<String,SurvivalCrafting.Status> data){
        if(!players.isEmpty())throw new IllegalStateException("Live survival restore forbidden");
        Map<String,SurvivalCrafting.Status> checked=new TreeMap<>();
        for(var entry:data.entrySet()){
            if(!entry.getKey().matches("acct_[a-f0-9]{64}"))
                throw new IllegalArgumentException("Invalid survival account owner");
            SurvivalCrafting validation=new SurvivalCrafting();
            validation.restoreStatus(entry.getValue());
            checked.put(entry.getKey(),validation.status());
        }
        accountSurvival.clear();accountSurvival.putAll(checked);
    }
    public synchronized Map<String,CharacterProgression.Snapshot> skillsSnapshot(){
        Map<String,CharacterProgression.Snapshot> out=new TreeMap<>(accountSkills);
        for(Player p:players.values())if(p.accountKey.startsWith("acct_"))
            out.put(p.accountKey,p.progression.snapshot());
        return Collections.unmodifiableMap(out);
    }
    public synchronized void restoreSkills(Map<String,CharacterProgression.Snapshot> data){
        if(!players.isEmpty())throw new IllegalStateException("Live skill restore forbidden");
        Map<String,CharacterProgression.Snapshot> checked=new TreeMap<>();
        for(var entry:data.entrySet()){
            if(!entry.getKey().matches("acct_[a-f0-9]{64}"))
                throw new IllegalArgumentException("Invalid account skill owner");
            CharacterProgression validation=new CharacterProgression();
            validation.restore(entry.getValue());
            checked.put(entry.getKey(),validation.snapshot());
        }
        accountSkills.clear();accountSkills.putAll(checked);
    }
    public synchronized Map<String,Profile> profilesSnapshot(){
        Map<String,Profile> result=new TreeMap<>(accountProfiles);
        for(Player p:players.values())if(p.accountKey.startsWith("acct_"))
            result.put(p.accountKey,savePlayer(p));
        return Collections.unmodifiableMap(result);
    }
    /** Called only during startup before sockets are accepted. */
    public synchronized void restoreProfiles(Map<String,Profile> persisted){
        if(!players.isEmpty())throw new IllegalStateException("Cannot overwrite live accounts");
        Map<String,Profile> validated=new LinkedHashMap<>();
        for(var entry:persisted.entrySet()){
            if(!entry.getKey().matches("acct_[a-f0-9]{64}")||!validProfile(entry.getValue()))
                throw new IllegalArgumentException("Corrupt account profile");
            validated.put(entry.getKey(),entry.getValue());
        }
        accountProfiles.clear();accountProfiles.putAll(validated);
        disconnectedDeathTicks.clear();
    }

    static boolean validRoleProfile(RoleProfile role,CharacterRoster.Faction faction){
        return role!=null&&FactionClasses.HARROWER_ID.equals(role.roleId())&&
            faction==CharacterRoster.Faction.THE_BEGOTTEN&&
            role.cooldownMs()>=0&&role.cooldownMs()<=SKITTER_COOLDOWN_MS;
    }

    synchronized Map<String,RoleProfile> roleProfilesSnapshot(){
        Map<String,RoleProfile> profiles=new TreeMap<>();
        accountRoles.forEach((key,role)->profiles.put(key,new RoleProfile(role.roleId(),remaining(role))));
        return Map.copyOf(profiles);
    }

    synchronized void restoreRoleProfiles(Map<String,RoleProfile> profiles){
        if(!players.isEmpty())throw new IllegalStateException("Live role restore forbidden");
        Map<String,SelectedRole> restored=new LinkedHashMap<>();
        for(var entry:profiles.entrySet()){
            String account=entry.getKey();
            RoleProfile role=entry.getValue();
            if(!accountProfiles.containsKey(account)||!validRoleProfile(role,factions.faction(account)))
                throw new IllegalArgumentException("Invalid saved account role");
            restored.put(account,new SelectedRole(role.roleId(),clock+role.cooldownMs()));
        }
        accountRoles.clear();
        accountRoles.putAll(restored);
    }

    private long clock;
    private final Map<Integer,Long> lastShotSequence=new HashMap<>();
    private final Map<Integer,Integer> shieldedShot=new HashMap<>();
    public static final int TURRET=0, HEALTH_STATION=1, REVIVE_STATION=2, BARRICADE=3, CAMP_STAKE=4, FIELD_FIRE=5, FIELD_BENCH=6, STORAGE_CRATE=7,
        UNRAVELED_SCRAP_OUTPOST=8,PENITENT_VOTIVE_ALTAR=9,BEGOTTEN_BROOD_NEST=10,
        CLAIM_HEART=11,HAND_WORKSHOP=12,DRY_STORE=13,COOKING_HEARTH=14,
        RAIN_CATCHER=15,CARGO_LAYDOWN=16,FORAGER_GARDEN=17,
        COMPOST_YARD=18,HERB_PLOT=19,CHARCOAL_KILN=20,
        STONE_FURNACE=21,FORGE=22,FREIGHT_BAY=23,MATERIALS_RECYCLER=24,
        UNRAVELED_MACHINIST_BAY=25,PENITENT_RELIQUARY=26,
        BEGOTTEN_SPORE_BASIN=27,
        STEAM_BOILER=28, MECHANICAL_SHAFT=29, METAL_PRESS=30,
        UNRAVELED_PRESSURE_SHOP=31, PENITENT_CANTOR_DAIS=32,
        BEGOTTEN_CHITIN_VAT=33,
        GENERATOR=34,ELECTRIC_BUS=35,PRECISION_LATHE=36,WATER_WORKS=37,
        UNRAVELED_SENSOR_LAB=38,PENITENT_CHOIR_RELAY=39,BEGOTTEN_MEMBRANE_LAB=40,
        CONVEYOR_LINE=41,AUTOMATIC_SORTER=42,INDUSTRIAL_WORKSHOP=43,
        ASSEMBLY_LINE=44,COMMAND_HALL=45,RESEARCH_ARCHIVE=46,
        SIGNAL_RELAY=47,SECURITY_GRID=48,FUEL_REFINERY=49,
        TERROR_COLLECTOR=50,NUTRIENT_DIGESTOR=51,
        UNRAVELED_DEFENSE_WORKS=52,PENITENT_WARD_SANCTUM=53,
        BEGOTTEN_ORGAN_LATTICE=54,UNRAVELED_RESILIENCE_GRID=55,
        PENITENT_DREAD_WORKS=56,BEGOTTEN_INCURSION_ANCHOR=57,
        INFIRMARY=58,MONUMENT_GRAVEYARD=59;
    public static final class Player {
        public final int id;
        public final CharacterProgression progression=new CharacterProgression();
        public final SurvivalCrafting survival=new SurvivalCrafting();
        public boolean ready;
        public long joinedAt,loadingDeadline,reloadAt=-100000,craftReadyAt;
        public double distanceTowardAthletics;
        public double x,y,angle,visibility;
        private double floorHeight,groundX,groundY;
        private int floorLevel,stairId=-1;
        private double walkedInCycle;
        private long lastWalkAt=-1;
        private PlayerMotion walkMotion;

        PlayerMotion motion(long now){
            if(!dead&&lastWalkAt>=0&&now-lastWalkAt<=250)
                return walkMotion;
            return PlayerMotion.idle(now,id);
        }

        public double elevation(){return floorHeight;}
        public boolean onGround(){return floorLevel==0&&stairId<0;}
        public CityTraversal.Pose walkingPose(){
            return new CityTraversal.Pose(x,y,floorHeight,floorLevel,stairId);
        }
        /** Vehicle seats, respawns and legacy profiles use the ground plane. */
        public void resetWalkingPose(){
            floorHeight=0;floorLevel=0;stairId=-1;groundX=x;groundY=y;
            resetWalkCycle();
        }

        private void resetWalkCycle(){
            walkedInCycle=0;lastWalkAt=-1;walkMotion=null;
        }

        public int hp=100,sanity=100,cash=150,scrap=4,medkits=2;
        public int pistolReserve=48,shellReserve=18,pistolClip=12,shellClip=6;
        public int classId,frags,flags;
        public String accountKey;
        public long lastHurt=-100000,shotAt=-100000,shadeUntil,abilityAt=-100000,respawnAt=-100000,moveAt;
        public boolean dead;
        /** Transient last-fatal-tick status, not a persisted corpse receipt. */
        public String lastDeathGraveyardStatus="NO_DEATH";
        /** Host-transient event ID; only authenticated loss receipts survive a checkpoint. */
        public String lastDeathEventId="";
        /** Independent host-only exposure clocks: food and water can run out at different times. */
        public long starvationMs,dehydrationMs;
        public long protectedUntil,lastSpawnAt=-100000;
        public int lastSpawnIndex=-1;
        public final int[] earlySpawnDeaths=new int[3];
        public double spawnX,spawnY;
        Player(int id,double x,double y,long now){
            this.id=id;this.x=x;this.y=y;moveAt=now;
            resetWalkingPose();
            accountKey="guest_"+id;
            joinedAt=now;
            loadingDeadline=now; // protection is armed by the actual network handshake
        }
    }
    public ArenaSystems(long seed){this(seed,false);}
    public ArenaSystems(long seed,boolean hardcore){
        this(seed, hardcore, CityLayout.Version.LEGACY);
    }
    public ArenaSystems(long seed, boolean hardcore, CityLayout.Version cityVersion) {
        this(new World(seed,cityVersion),hardcore);
    }
    ArenaSystems(World world,boolean hardcore) {
        this.hardcore=hardcore;
        this.world=Objects.requireNonNull(world);vehicles=new Vehicles(world);
        cargo=new CargoHaulage(world,vehicles);
        cityLoot=new CityLootEconomy(world);
        arsenal=new ArsenalSystems(this);
        thrown=new ThrownDeployables(this);
    }
    public synchronized Player join(int id){
        if(players.containsKey(id))throw new IllegalArgumentException("duplicate peer");
        double[] arrival=clearArrival();
        Player p=new Player(id,arrival[0],arrival[1],clock);
        players.put(id,p);
        arsenal.join(id);
        // Disposable guest peers have no durable property claim; only authenticated accounts do.
        refreshVisibility(p);return p;
    }

    private double[] clearArrival(){
        for(double[] spawn:world.spawns)
            if(free(spawn[0],spawn[1]))return spawn;
        // An arrival or blocked saved position can still use the floor around an occupied spawn.
        for(double[] spawn:world.spawns)
            for(int dy=-1;dy<=1;dy++)for(int dx=-1;dx<=1;dx++){
                double x=spawn[0]+dx,y=spawn[1]+dy;
                if(free(x,y))return new double[]{x,y};
            }
        for(int y=1;y<World.SIZE-1;y++)for(int x=1;x<World.SIZE-1;x++)
            if(free(x+.5,y+.5))return new double[]{x+.5,y+.5};
        throw new IllegalStateException("No clear city arrival point");
    }
    public synchronized void leave(int id){
        arsenal.leave(id);
        vehicles.disconnect(id);
        Player departing=players.remove(id);
        if(departing!=null){
            if(departing.accountKey.startsWith("acct_")){
                accountProfiles.put(departing.accountKey,savePlayer(departing));
                accountSkills.put(departing.accountKey,departing.progression.snapshot());
                accountSurvival.put(departing.accountKey,departing.survival.status());
                if(departing.dead)disconnectedDeathTicks.put(departing.accountKey,departing.respawnAt);
                else disconnectedDeathTicks.remove(departing.accountKey);
            }
            raidProtection.logout(departing.accountKey,System.currentTimeMillis());
        }
        lastShotSequence.remove(id);
    }
    /** Only the host may assign a verified session identity, never raw client user IDs. */
    public synchronized boolean assignAccount(int id,String key){
        Player p=players.get(id);
        if(p==null||key==null||!key.matches("acct_[a-f0-9]{64}"))return false;
        for(Player other:players.values())
            if(other.id!=id&&other.accountKey.equals(key))return false;
        if(p.accountKey.equals(key))return true;
        String prior=p.accountKey;
        raidProtection.logout(prior,System.currentTimeMillis());
        p.accountKey=key;
        arsenal.bind(id,key);
        raidProtection.login(key,System.currentTimeMillis());
        for(World.Device d:world.devices)if(d.ownerId==id&&prior.equals(d.ownerKey))
            d.ownerKey=key;
        Profile saved=accountProfiles.get(key);
        if(saved!=null)applyProfile(p,saved);
        CharacterProgression.Snapshot skills=accountSkills.get(key);
        if(skills!=null)p.progression.restore(skills);
        SurvivalCrafting.Status supplies=accountSurvival.get(key);
        if(supplies!=null)p.survival.restoreStatus(supplies);
        return true;
    }
    /** Network server calls this when accepting a real, authenticated loading session. */
    public synchronized boolean beginLoading(int id){
        Player p=players.get(id);
        if(p==null||p.dead)return false;
        p.ready=false;p.joinedAt=clock;
        p.loadingDeadline=clock+15_000;
        p.protectedUntil=clock+10_000;
        return true;
    }
    /** One-shot readiness proof after scene/model loading; cannot be spammed. */
    public synchronized boolean sceneReady(int id){
        Player p=player(id);
        if(p==null||p.dead||p.ready||clock>=p.loadingDeadline)return false;
        p.ready=true;
        p.protectedUntil=Math.min(p.loadingDeadline,clock+6000);
        return true;
    }
    public synchronized CharacterProgression.View progression(int id){
        Player p=player(id);
        return p==null?null:p.progression.view();
    }
    /** Explicit once-only faction enrollment, separate from private crew membership. */
    public synchronized boolean enrollFaction(int id,CharacterRoster.Faction faction){
        Player player=players.get(id);
        if(player==null||player.dead||!player.accountKey.startsWith("acct_"))return false;
        if(!factions.enroll(player.accountKey,faction))return false;
        refreshVisibility(player);
        return true;
    }
    public synchronized boolean allied(int firstId,int secondId){
        Player a=players.get(firstId),b=players.get(secondId);
        return a!=null&&b!=null&&factions.allied(a.accountKey,b.accountKey);
    }
    private void breakGrace(Player p){p.protectedUntil=0;}
    public synchronized Collection<Player> roster(){return List.copyOf(players.values());}
    public synchronized Player player(int id){return players.get(id);}
    public synchronized long time(){return clock;}
    public synchronized void choose(int id,int classId){
        Player p=player(id);
        if(p==null||!legacyClassAllowed(p,classId))return;
        p.classId=classId;
    }
    private boolean legacyClassAllowed(Player p,int classId){
        if(classId<0||classId>=4)return false;
        CharacterRoster.Faction affiliation=factions.faction(p.accountKey);
        return affiliation==null||affiliation==(classId==3?
            CharacterRoster.Faction.THE_PENITENT:CharacterRoster.Faction.THE_UNRAVELED);
    }
    /** Explicit typed selection after authentication and enrollment, independent of scene readiness. */
    public synchronized boolean chooseRole(int id,String roleId){
        Player p=players.get(id);
        if(p==null||p.dead||!FactionClasses.HARROWER_ID.equals(roleId)||!harrowerEligible(p))return false;
        if(accountRoles.putIfAbsent(p.accountKey,new SelectedRole(roleId,clock))==null)
            p.resetWalkCycle();
        return true;
    }

    private boolean harrowerEligible(Player p){
        return p.accountKey.startsWith("acct_")&&
            factions.faction(p.accountKey)==CharacterRoster.Faction.THE_BEGOTTEN;
    }

    private SelectedRole selectedRole(Player p){
        return p!=null&&harrowerEligible(p)?accountRoles.get(p.accountKey):null;
    }

    public synchronized String selectedRoleId(int id){
        SelectedRole role=selectedRole(players.get(id));
        return role==null?null:role.roleId();
    }

    private long remaining(SelectedRole role){
        return role==null?0:Math.max(0,role.readyAt()-clock);
    }

    public synchronized long skitterCooldownMs(int id){
        return remaining(selectedRole(players.get(id)));
    }
    /** One coarse direction to the closest eligible hostile, using the authoritative floor and cover. */
    synchronized FearScent fearScent(int id) {
        Player source = players.get(id);
        if (selectedRole(source) == null || source.dead || !source.ready || source.stairId >= 0) return null;
        Player nearest = null;
        double nearestDistance = FearScent.RANGE;
        List<Vehicles.State> cars = source.onGround() ? vehicles.states() : List.of();
        for (Player target : players.values()) {
            if (target.sanity >= FearScent.SANITY_THRESHOLD || !harrowerCanSense(source, target)) continue;
            double dx = target.x - source.x, dy = target.y - source.y;
            double distance = Math.hypot(dx, dy);
            if (!Double.isFinite(distance) || distance < .01 || distance > nearestDistance
                || (distance == nearestDistance && nearest != null && target.id > nearest.id)
                || !clearOnLevel(source.floorLevel, source.x, source.y, target.x, target.y)
                || awarenessBlockedByVehicle(cars, source, dx, dy)) continue;
            nearest = target;
            nearestDistance = distance;
        }
        return nearest == null ? null : FearScent.direction(nearest.x - source.x, nearest.y - source.y);
    }

    private boolean harrowerCanSense(Player source, Player target) {
        return target != source && !target.dead && target.ready && target.floorLevel == source.floorLevel
            && target.stairId < 0 && !factions.allied(source.accountKey, target.accountKey);
    }

    private static boolean awarenessBlockedByVehicle(List<Vehicles.State> cars, Player source, double dx, double dy) {
        for (var car : cars) {
            if (car.hp() <= 0) continue;
            double fraction = ((car.x() - source.x) * dx + (car.y() - source.y) * dy) / (dx * dx + dy * dy);
            if (fraction > 0 && fraction < 1 && Math.hypot(car.x() - source.x - fraction * dx,
                    car.y() - source.y - fraction * dy) < .90) return true;
        }
        return false;
    }

    synchronized long listeningHorrorCooldownMs(int id) {
        Player source = players.get(id);
        if (selectedRole(source) == null) return 0;
        ListeningCast cast = listeningCasts.get(source.accountKey);
        return cast == null ? 0 : Math.max(0, cast.startedAt + ListeningHorror.COOLDOWN_MS - clock);
    }

    synchronized ListeningHorror.Result beginListeningHorror(int id, long sequence) {
        Player source = players.get(id);
        if (selectedRole(source) == null || sequence <= 0)
            return new ListeningHorror.Result(ListeningHorror.Status.ROLE_REQUIRED, 0, 0);
        long cooldown = listeningHorrorCooldownMs(id);
        if (source.dead || !source.ready || source.stairId >= 0 || vehicles.carDrivenBy(id) >= 0)
            return new ListeningHorror.Result(ListeningHorror.Status.NOT_READY, 0, cooldown);
        if (cooldown > 0) return new ListeningHorror.Result(ListeningHorror.Status.COOLDOWN, 0, cooldown);
        listeningCasts.put(source.accountKey, new ListeningCast(id, sequence, clock));
        return new ListeningHorror.Result(ListeningHorror.Status.OK, ListeningHorror.ACTIVE_MS,
            ListeningHorror.COOLDOWN_MS);
    }

    /** Arm only after the connection worker has queued the activation result in the peer's FIFO. */
    synchronized void armListeningHorror(int id, long sequence) {
        Player source = players.get(id);
        if (selectedRole(source) == null) return;
        ListeningCast cast = listeningCasts.get(source.accountKey);
        if (cast == null || cast.armed || cast.playerId != id || cast.sequence != sequence) return;
        cast.startedAt = cast.nextPulseAt = clock;
        cast.armed = true;
        breakGrace(source);
    }

    synchronized ListeningHorror.Pulse pollListeningHorror(int id) {
        Player source = players.get(id);
        if (selectedRole(source) == null) return null;
        ListeningCast cast = listeningCasts.get(source.accountKey);
        if (cast == null || !cast.armed || cast.cancelled || cast.playerId != id
            || clock >= cast.startedAt + ListeningHorror.ACTIVE_MS)
            return null;
        if (source.dead) {
            cast.cancelled = true;
            return null;
        }
        if (clock < cast.nextPulseAt) return null;
        cast.nextPulseAt = clock + ListeningHorror.PULSE_MS;
        int directions = 0;
        if (source.ready && source.stairId < 0 && vehicles.carDrivenBy(id) < 0) {
            List<Vehicles.State> cars = source.onGround() ? vehicles.states() : List.of();
            for (Player target : players.values()) {
                if (!harrowerCanSense(source, target) || target.motion(clock).clip() != PlayerMotion.Clip.WALK) continue;
                double dx = target.x - source.x, dy = target.y - source.y;
                double distance = Math.hypot(dx, dy);
                if (!(distance >= .01 && distance <= ListeningHorror.RANGE)
                    || !clearOnLevel(source.floorLevel, source.x, source.y, target.x, target.y)
                    || awarenessBlockedByVehicle(cars, source, dx, dy)) continue;
                directions |= 1 << FearScent.direction(dx, dy).ordinal();
            }
        }
        return new ListeningHorror.Pulse(cast.sequence, directions);
    }

    public static double clamp(double x,double lo,double hi){return Math.max(lo,Math.min(hi,x));}
    public static double opacity(double visibility){return clamp(visibility,0,1);}
    public static double transparencyPercent(double visibility){return (1-opacity(visibility))*100.0;}
    private boolean free(double x,double y){
        if(!world.canWalk(x,y)||thrown.occupied(x,y))return false;
        for(Vehicles.State car:vehicles.states())
            if(car.hp()>0&&Math.hypot(car.x()-x,car.y()-y)<.90)return false;
        for(World.Device d:world.devices)
            if(d.hp>0&&(d.kind==BARRICADE||d.kind==FIELD_BENCH)&&
                Math.hypot(d.x-x,d.y-y)<(d.kind==FIELD_BENCH?.63:.52))
                return false;
        return true;
    }
    boolean clear(double x,double y,double tx,double ty){
        if(!world.lineClear(x,y,tx,ty))return false;
        double len=Math.hypot(tx-x,ty-y);
        for(World.Device d:world.devices){
            if(d.hp<=0||(d.kind!=BARRICADE&&d.kind!=FIELD_BENCH))continue;
            double t=clamp(((d.x-x)*(tx-x)+(d.y-y)*(ty-y))/(len*len+1e-9),0,1);
            if(Math.hypot(x+(tx-x)*t-d.x,y+(ty-y)*t-d.y)<
                (d.kind==FIELD_BENCH?.43:.36))return false;
        }
        return !thrown.blocksLine(x,y,tx,ty);
    }
    /** The ground map and upper footprint have independent solid boundaries. */
    boolean clearOnLevel(int level,double x,double y,double tx,double ty){
        return level==0?clear(x,y,tx,ty):world.cityTraversal.clearOnLevel(level,x,y,tx,ty);
    }
    /** Crouch/sprint are intents; host caps actual movement to reject teleport attempts. */
    public synchronized boolean move(int id,double x,double y,double angle,int flags){
        return move(id,x,y,angle,flags,id>=0);
    }

    synchronized boolean move(int id,double x,double y,double angle,int flags,boolean cityFloors){
        Player p=player(id);
        if(p==null||p.dead||vehicles.carDrivenBy(id)>=0||!Double.isFinite(x)||!Double.isFinite(y)||!Double.isFinite(angle))return false;
        long elapsed=Math.max(0,clock-p.moveAt);
        double max=((flags&1)!=0?1.20:(flags&2)!=0?4.30:2.85)*p.progression.movementMultiplier()*arsenal.speed(p);
        double permitted=.33+Math.min(elapsed,500)*max*thrown.moveFactor(p)/1000;
        double distance=Math.hypot(x-p.x,y-p.y);
        if(distance>permitted)return false;
        int steps=Math.max(1,(int)Math.ceil(distance/(cityFloors?WALK_SWEEP_METRES:.18)));
        CityTraversal.Pose pose=p.walkingPose();
        double groundX=p.onGround()?p.x:p.groundX,groundY=p.onGround()?p.y:p.groundY;
        for(int step=1;step<=steps;step++){
            double q=step/(double)steps;
            double nx=p.x+(x-p.x)*q,ny=p.y+(y-p.y)*q;
            CityTraversal.Pose next=cityFloors?world.cityTraversal.step(pose,nx,ny):
                new CityTraversal.Pose(nx,ny,0,0,-1);
            if(next==null)return false;
            if(next.level()==0&&(next.stair()<0||next.elevation()<.50)&&!free(nx,ny))return false;
            if(next.level()==0&&next.stair()<0){groundX=nx;groundY=ny;}
            pose=next;
        }
        double travelled=distance;
        if(travelled>1e-4){
            double cycle=selectedRole(p)==null?PlayerMotion.WALK_METRES:PlayerMotion.HARROWER_WALK_METRES;
            p.walkedInCycle=(p.walkedInCycle+travelled)%cycle;
            p.walkMotion=PlayerMotion.walk(p.walkedInCycle,cycle);
            p.lastWalkAt=clock;
        }
        p.x=x;p.y=y;p.angle=angle;p.flags=flags&3;p.moveAt=clock;
        p.floorHeight=pose.elevation();p.floorLevel=pose.level();p.stairId=pose.stair();
        p.groundX=groundX;p.groundY=groundY;
        // Athletics XP needs actual distance walked, not idle movement packet spam.
        p.distanceTowardAthletics=Math.min(30,p.distanceTowardAthletics+travelled);
        if(p.distanceTowardAthletics>=25&&
           p.progression.reward(CharacterProgression.Skill.ATHLETICS,6,clock,20_000)>0)
            p.distanceTowardAthletics-=25;
        // Spawn/login grace permits a brief non-offensive escape to cover.
        refreshVisibility(p);return true;
    }
    public synchronized void refreshVisibility(Player p){
        boolean avenue=(int)p.x%12<3||(int)p.y%12<3;
        double v=.36+(avenue?.25:-.14);
        if((p.flags&1)!=0)v-=.28;
        if((p.flags&2)!=0)v+=.29;
        if(clock-p.shotAt<250)v+=.38;
        if(p.classId==2&&p.shadeUntil>clock&&legacyClassAllowed(p,2))v-=.72;
        p.visibility=opacity(v)*thrown.visibilityFactor(p);
    }
    public synchronized void damage(Player p,int hp,int sanity) {
        if(p==null||p.dead||clock<p.protectedUntil)return;
        int effectiveHp=Math.max(0,hp);
        effectiveHp-=thrown.absorb(p,effectiveHp);
        applyHostDamage(p,effectiveHp,sanity);
    }
    /** Direct environmental injury bypasses tactical projectile shields but
     * still respects the host's nonoffensive arrival grace and normal death. */
    private void applyDeprivationDamage(Player p,int hp){
        if(p==null||p.dead||clock<p.protectedUntil||hp<=0)return;
        applyHostDamage(p,hp,0);
    }
    /** Canonical, read-only fingerprint of the current host-owned carried
     * representations. This is NOT an item-instance list and cannot restore gear.
     * It detects omitted legacy, survival and arsenal fields during migration. */
    private String deathInventoryFingerprint(Player p){
        ArsenalSystems.View equipped=arsenal.view(p.id);
        if(equipped==null)throw new IllegalStateException("Absent authoritative arsenal");
        try{
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            try(DataOutputStream out=new DataOutputStream(bytes)){
                out.writeInt(0x444c4132); // loss-audit schema 2: actual gun identities
                out.writeUTF(p.accountKey);
                out.writeInt(p.cash);out.writeInt(p.scrap);out.writeInt(p.medkits);
                out.writeInt(p.pistolReserve);out.writeInt(p.shellReserve);
                out.writeInt(p.pistolClip);out.writeInt(p.shellClip);
                out.writeInt(SurvivalCrafting.Item.values().length);
                for(SurvivalCrafting.Item item:SurvivalCrafting.Item.values())
                    out.writeInt(p.survival.count(item));
                out.writeLong(equipped.owned());out.writeInt(equipped.selected());
                Map<Integer,String> identities=arsenal.ownedItemInstances(p.id);
                for(int w=0;w<32;w++)out.writeUTF(identities.getOrDefault(w,""));
                for(int n:equipped.clip())out.writeInt(n);
                for(int n:equipped.reserve())out.writeInt(n);
                for(int n:equipped.materials())out.writeInt(n);
            }
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        }catch(IOException|NoSuchAlgorithmException impossible){
            throw new IllegalStateException("Host death inventory audit failed",impossible);
        }
    }
    /** Every lethal cause funnels through the same inventory, arsenal and
     * normal/hardcore XP loss. Never create an alternate survival death path. */
    private void applyHostDamage(Player p,int hp,int sanity){
        p.hp=Math.max(0,p.hp-Math.max(0,hp));
        p.sanity=Math.max(0,p.sanity-Math.max(0,sanity));
        p.lastHurt=clock;
        if(p.hp==0){
            // Take a canonical pre-wipe account inventory audit. It becomes
            // durable ONLY after a paired HostCheckpoint commit.
            Map<Integer,String> lostGunInstances=arsenal.ownedItemInstances(p.id);
            String fingerprint=deathInventoryFingerprint(p);
            String eventId=UUID.randomUUID().toString();
            p.lastDeathEventId=eventId;
            if(p.accountKey.matches("acct_[a-f0-9]{64}")){
                DeathLossAudit previous=deathLossAudits.get(p.accountKey);
                long sequence=previous==null?1:Math.addExact(previous.sequence(),1);
                deathLossAudits.put(p.accountKey,
                    new DeathLossAudit(eventId,sequence,fingerprint,lostGunInstances));
            }
            // Never imply inventory is insured before an atomic corpse journal exists.
            p.lastDeathGraveyardStatus=inspectGraveyardForDeath(p).reason();
            p.dead=true;p.respawnAt=clock;p.protectedUntil=0;
            p.starvationMs=0;p.dehydrationMs=0;
            if(hardcore){
                p.progression.resetCharacter();
                p.frags=0;
                // Character's affiliation and account authentication survive;
                // earned proficiency, achievements and personal score do not.
            }else p.progression.died();
            // No graveyard has been commissioned: legacy carried resources are lost.
            p.cash=0;p.scrap=0;p.medkits=0;
            p.pistolClip=0;p.shellClip=0;p.pistolReserve=0;p.shellReserve=0;
            p.survival.clearOnDeath();
            arsenal.clearOnDeath(p.id);
            if(p.lastSpawnIndex>=0&&clock-p.lastSpawnAt<5000)
                p.earlySpawnDeaths[p.lastSpawnIndex]=Math.min(10,p.earlySpawnDeaths[p.lastSpawnIndex]+1);
        }
    }
    public synchronized boolean pickup(int id,int itemIndex){
        Player p=player(id);
        if(p==null||p.dead||itemIndex<0||itemIndex>=world.pickups.size())return false;
        World.Pickup item=world.pickups.get(itemIndex);
        if(!item.reachableFrom(p.walkingPose()))return false;
        item.taken=true;
        breakGrace(p);
        p.progression.reward(CharacterProgression.Skill.SCAVENGING,8,clock,3000);
        switch(item.kind){
            case 0 -> p.hp=Math.min(100,p.hp+30);
            case 1 -> p.sanity=Math.min(100,p.sanity+30);
            case 2 -> p.pistolReserve+=24;
            case 3 -> p.shellReserve+=10;
            case 4 -> p.cash+=50;
            case 5 -> p.scrap+=2;
            case 6 -> p.medkits++;
            default -> throw new IllegalStateException("Invalid pickup kind");
        }
        return true;
    }
    /** The city pickup packet must match the object under the actual host-owned aim. */
    public synchronized boolean interactPickup(int playerId,int index){
        Player p=players.get(playerId);
        if(p==null||p.dead||index<0||index>=world.pickups.size())return false;
        var pose=p.walkingPose();
        InteractionFocus.Target target=InteractionFocus.pick(p.x,p.y,p.angle,world.pickupCandidates(pose),
            (x,y,a,b)->world.interactionSight(pose.level(),x,y,a,b));
        return target!=null&&target.id()==index&&pickup(playerId,index);
    }
    public synchronized boolean useMedkit(int id){
        Player p=player(id);
        if(p==null||p.dead||p.medkits<=0||p.hp>=100)return false;
        breakGrace(p);p.medkits--;p.hp=Math.min(100,p.hp+55);return true;
    }
    public synchronized boolean reload(int id,int weapon){
        Player p=player(id);if(p==null||p.dead)return false;
        if(clock<p.reloadAt)return false;
        if(weapon==0){
            int rounds=Math.min(12-p.pistolClip,p.pistolReserve);
            if(rounds<=0)return false;
            p.pistolReserve-=rounds;p.pistolClip+=rounds;
            p.reloadAt=clock+Math.round(1700*p.progression.reloadMultiplier());
            breakGrace(p);return true;
        }
        if(weapon==1){
            int rounds=Math.min(6-p.shellClip,p.shellReserve);
            if(rounds<=0)return false;
            p.shellReserve-=rounds;p.shellClip+=rounds;
            p.reloadAt=clock+Math.round(2400*p.progression.reloadMultiplier());
            breakGrace(p);return true;
        }
        return false;
    }
    public synchronized boolean ability(int id){
        Player p=player(id);
        if(p==null||p.dead||!legacyClassAllowed(p,p.classId)||clock-p.abilityAt<18000)return false;
        p.abilityAt=clock;
        breakGrace(p);
        switch(p.classId){
            case 0 -> {p.cash+=35;p.scrap++;}
            case 1 -> {p.hp=Math.min(100,p.hp+55);p.sanity=Math.min(100,p.sanity+20);}
            case 2 -> p.shadeUntil=clock+7000;
            case 3 -> {
                p.sanity=Math.min(100,p.sanity+45);
                if(p.onGround())for(World.Npc n:world.npcs)
                    if(n.hp>0&&Math.hypot(n.x-p.x,n.y-p.y)<4)n.hp-=38;
            }
            default -> throw new IllegalStateException("class outside roster");
        }
        refreshVisibility(p);return true;
    }

    public record AbilityResult(boolean activated,String reason,CityTraversal.Pose pose,long cooldownMs){}

    /** Sweep the host's heading along the ground and charge only after actual movement. */
    public synchronized AbilityResult useSelectedPrimary(int id){
        Player p=players.get(id);
        SelectedRole role=selectedRole(p);
        long cooldown=remaining(role);
        if(role==null)return skitterResult(p,"ROLE_REQUIRED",cooldown);
        if(p.dead||!p.ready)return skitterResult(p,"NOT_READY",cooldown);
        if(!p.onGround()||vehicles.carDrivenBy(id)>=0)
            return skitterResult(p,"NOT_GROUNDED",cooldown);
        if(cooldown>0)return skitterResult(p,"COOLDOWN",cooldown);
        if(!Double.isFinite(p.angle)||!free(p.x,p.y))return skitterResult(p,"BLOCKED",0);

        double dx=Math.cos(p.angle)*SKITTER_METRES,dy=Math.sin(p.angle)*SKITTER_METRES;
        int steps=(int)Math.ceil(SKITTER_METRES/WALK_SWEEP_METRES);
        CityTraversal.Pose pose=p.walkingPose();
        for(int step=1;step<=steps;step++){
            double progress=step/(double)steps;
            double x=p.x+dx*progress,y=p.y+dy*progress;
            CityTraversal.Pose next=world.cityTraversal.step(pose,x,y);
            if(next==null||next.level()!=0||next.stair()>=0||!free(x,y))break;
            pose=next;
        }
        if(pose.x()==p.x&&pose.y()==p.y)return skitterResult(p,"BLOCKED",0);
        p.x=pose.x();p.y=pose.y();p.resetWalkingPose();p.moveAt=clock;
        breakGrace(p);
        refreshVisibility(p);
        accountRoles.put(p.accountKey,new SelectedRole(role.roleId(),clock+SKITTER_COOLDOWN_MS));
        return skitterResult(p,"OK",SKITTER_COOLDOWN_MS);
    }

    private static AbilityResult skitterResult(Player p,String reason,long cooldown){
        return new AbilityResult("OK".equals(reason),reason,p==null?null:p.walkingPose(),cooldown);
    }
    /** Correlates each client shot with an independently checked server damage result. */
    public record ShotReport(long sequence,boolean fired,String status,int targetId,int damage,int ammo){}
    private static int ammo(Player p,int weapon){
        if(p==null)return 0;
        return weapon==0?p.pistolClip:weapon==1?p.shellClip:0;
    }
    public synchronized ShotReport fireReport(int id,int weapon,long sequence){
        Player shooter=player(id);
        int remaining=ammo(shooter,weapon);
        if(shooter==null||sequence<=0)return new ShotReport(sequence,false,"INVALID",0,0,remaining);
        Long last=lastShotSequence.get(id);
        if(last!=null&&sequence<=last)return new ShotReport(sequence,false,"DUPLICATE",0,0,remaining);
        lastShotSequence.put(id,sequence);
        if(shooter.dead)return new ShotReport(sequence,false,"DEAD",0,0,remaining);
        if(weapon<0||weapon>1)return new ShotReport(sequence,false,"WEAPON",0,0,remaining);
        if(clock-shooter.shotAt<(weapon==0?210:850))
            return new ShotReport(sequence,false,"COOLDOWN",0,0,remaining);
        if(remaining==0)return new ShotReport(sequence,false,"NO_AMMO",0,0,remaining);
        Map<Integer,Integer> before=new HashMap<>();
        for(Player other:players.values())if(other.id!=id)before.put(other.id,other.hp);
        int[] deviceHealth=new int[world.devices.size()];
        for(int i=0;i<deviceHealth.length;i++)deviceHealth[i]=world.devices.get(i).hp;
        int[] vehicleHealth=new int[vehicles.states().size()];
        for(Vehicles.State car:vehicles.states())vehicleHealth[car.id()]=car.hp();
        int[] npcHealth=new int[world.npcs.size()];
        for(int i=0;i<npcHealth.length;i++)npcHealth[i]=world.npcs.get(i).hp;
        if(!fire(id,weapon))return new ShotReport(sequence,false,"REJECTED",0,0,ammo(shooter,weapon));
        for(Player other:players.values()){
            Integer previous=before.get(other.id);
            if(previous!=null&&other.hp<previous)
                return new ShotReport(sequence,true,"PLAYER",other.id,previous-other.hp,ammo(shooter,weapon));
        }
        for(int i=0;i<npcHealth.length;i++){
            if(world.npcs.get(i).hp<npcHealth[i])
                return new ShotReport(sequence,true,"NPC",i,npcHealth[i]-world.npcs.get(i).hp,ammo(shooter,weapon));
        }
        for(Vehicles.State car:vehicles.states()){
            if(car.hp()<vehicleHealth[car.id()])
                return new ShotReport(sequence,true,"VEHICLE",car.id(),
                    vehicleHealth[car.id()]-car.hp(),ammo(shooter,weapon));
        }
        for(int i=0;i<deviceHealth.length;i++){
            if(world.devices.get(i).hp<deviceHealth[i])
                return new ShotReport(sequence,true,"DEVICE",i,
                    deviceHealth[i]-world.devices.get(i).hp,ammo(shooter,weapon));
        }
        Integer shield=shieldedShot.remove(id);
        if(shield!=null)return new ShotReport(sequence,true,"SHIELDED",shield,0,ammo(shooter,weapon));
        return new ShotReport(sequence,true,"MISS",0,0,ammo(shooter,weapon));
    }
    public synchronized boolean fire(int id,int weapon){
        Player p=player(id);
        if(p==null||p.dead||vehicles.carDrivenBy(id)>=0||weapon<0||weapon>1)return false;
        shieldedShot.remove(id);
        long cooldown=weapon==0?210:850;
        if(clock-p.shotAt<cooldown)return false;
        if(weapon==0&&p.pistolClip<=0||weapon==1&&p.shellClip<=0)return false;
        if(weapon==0)p.pistolClip--;else p.shellClip--;
        breakGrace(p); // offensive action immediately ends all invulnerability.
        p.shotAt=clock;refreshVisibility(p);
        double max=weapon==0?12:4.5;
        Object target=null;
        double nearest=max;
        for(Player other:players.values()){
            if(other.id==p.id||other.dead)continue;
            double range=Math.hypot(other.x-p.x,other.y-p.y);
            if(range>=nearest||range<.01||Math.abs(p.elevation()-other.elevation())>=.75||
               !clearOnLevel(p.floorLevel,p.x,p.y,other.x,other.y))continue;
            double diff=Math.atan2(Math.sin(Math.atan2(other.y-p.y,other.x-p.x)-p.angle),
                                    Math.cos(Math.atan2(other.y-p.y,other.x-p.x)-p.angle));
            if(Math.abs(diff)<=Math.atan2(.4,range)){nearest=range;target=other;}
        }
        for(World.Npc n:world.npcs){
            // World monsters and Begotten are permanently allied.
            if(n.hp<=0||factions.faction(p.accountKey)==
                CharacterRoster.Faction.THE_BEGOTTEN)continue;
            double range=Math.hypot(n.x-p.x,n.y-p.y);
            if(!p.onGround()||range>=nearest||range<.01||!clear(p.x,p.y,n.x,n.y))continue;
            double diff=Math.atan2(Math.sin(Math.atan2(n.y-p.y,n.x-p.x)-p.angle),
                                    Math.cos(Math.atan2(n.y-p.y,n.x-p.x)-p.angle));
            if(Math.abs(diff)<=Math.atan2(.4,range)){nearest=range;target=n;}
        }
        for(int i=0;i<world.devices.size();i++){
            World.Device d=world.devices.get(i);
            if(!p.onGround()||d.hp<=0||p.id==d.ownerId||p.accountKey.equals(d.ownerKey)||
               factions.allied(p.accountKey,d.ownerKey))continue;
            double range=Math.hypot(d.x-p.x,d.y-p.y);
            if(range>=nearest||range<.01||!world.lineClear(p.x,p.y,d.x,d.y))continue;
            double diff=Math.atan2(Math.sin(Math.atan2(d.y-p.y,d.x-p.x)-p.angle),
                Math.cos(Math.atan2(d.y-p.y,d.x-p.x)-p.angle));
            if(Math.abs(diff)<=Math.atan2(.43,range)){nearest=range;target=d;}
        }
        for(Vehicles.State car:vehicles.states()){
            if(car.hp()<=0)continue;
            double range=Math.hypot(car.x()-p.x,car.y()-p.y);
            if(!p.onGround()||range>=nearest||range<.2||!clear(p.x,p.y,car.x(),car.y()))continue;
            double diff=Math.atan2(Math.sin(Math.atan2(car.y()-p.y,car.x()-p.x)-p.angle),
                                   Math.cos(Math.atan2(car.y()-p.y,car.x()-p.x)-p.angle));
            if(Math.abs(diff)<=Math.atan2(.65,range)){nearest=range;target=car;}
        }
        int amount=(int)Math.round((weapon==0?25:Math.max(18,70-(int)(nearest*8)))*
            p.progression.damageMultiplier());
        if(target instanceof Player victim){
            if(factions.allied(p.accountKey,victim.accountKey)){
                shieldedShot.put(id,victim.id);return true; // ally absorbs shot; no shoot-through
            }
            boolean wasAlive=!victim.dead;damage(victim,amount,weapon==1?6:2);
            if(wasAlive&&victim.dead){p.frags++;p.cash+=25;
                p.progression.reward(CharacterProgression.Skill.MARKSMANSHIP,80,clock,1000);
            }
        } else if(target instanceof World.Device device){
            int index=world.devices.indexOf(device);
            if(!damageDevice(id,index,amount,System.currentTimeMillis()) &&
               raidProtection.protectedOffline(device.ownerKey,System.currentTimeMillis()))
                shieldedShot.put(id,index);
        } else if(target instanceof World.Npc npc){
            npc.hp-=amount;
            if(npc.hp<=0){p.frags++;p.cash+=25;
                p.progression.reward(CharacterProgression.Skill.MARKSMANSHIP,
                    25L+CharacterProgression.monsterLevel(world.seed,npc)*5L,clock,800);
            }
        } else if(target instanceof Vehicles.State car){
            if(vehicles.damageCar(car.id(),amount))cargo.advance(0);
        }
        return true;
    }
    /** The three first industrial facilities are different manufacturing
     * civilizations, and must retain their own legal recipe/cost/tech spine. */
    public static String factionFacility(int kind){
        return switch(kind){
            case UNRAVELED_SCRAP_OUTPOST -> "unraveled-scrap-outpost";
            case PENITENT_VOTIVE_ALTAR -> "penitent-votive-altar";
            case BEGOTTEN_BROOD_NEST -> "begotten-brood-nest";
            case CLAIM_HEART -> "claim-heart";
            case HAND_WORKSHOP -> "hand-workshop";
            case DRY_STORE -> "dry-store";
            case COOKING_HEARTH -> "cooking-hearth";
            case RAIN_CATCHER -> "rain-catcher";
            case CARGO_LAYDOWN -> "cargo-laydown";
            case FORAGER_GARDEN -> "forager-garden";
            case COMPOST_YARD -> "compost-yard";
            case HERB_PLOT -> "herb-plot";
            case CHARCOAL_KILN -> "charcoal-kiln";
            case STONE_FURNACE -> "stone-furnace";
            case FORGE -> "forge";
            case FREIGHT_BAY -> "freight-bay";
            case MATERIALS_RECYCLER -> "materials-recycler";
            case UNRAVELED_MACHINIST_BAY -> "unraveled-machinist-bay";
            case PENITENT_RELIQUARY -> "penitent-reliquary";
            case BEGOTTEN_SPORE_BASIN -> "begotten-spore-basin";
            case STEAM_BOILER -> "steam-boiler";
            case MECHANICAL_SHAFT -> "mechanical-shaft";
            case METAL_PRESS -> "metal-press";
            case UNRAVELED_PRESSURE_SHOP -> "unraveled-pressure-shop";
            case PENITENT_CANTOR_DAIS -> "penitent-cantor-dais";
            case BEGOTTEN_CHITIN_VAT -> "begotten-chitin-vat";
            case GENERATOR -> "generator";
            case ELECTRIC_BUS -> "electric-bus";
            case PRECISION_LATHE -> "precision-lathe";
            case WATER_WORKS -> "water-works";
            case UNRAVELED_SENSOR_LAB -> "unraveled-sensor-lab";
            case PENITENT_CHOIR_RELAY -> "penitent-choir-relay";
            case BEGOTTEN_MEMBRANE_LAB -> "begotten-membrane-lab";
            case CONVEYOR_LINE -> "conveyor-line";
            case AUTOMATIC_SORTER -> "automatic-sorter";
            case INDUSTRIAL_WORKSHOP -> "industrial-workshop";
            case ASSEMBLY_LINE -> "assembly-line";
            case COMMAND_HALL -> "command-hall";
            case RESEARCH_ARCHIVE -> "research-archive";
            case SIGNAL_RELAY -> "signal-relay";
            case SECURITY_GRID -> "security-grid";
            case FUEL_REFINERY -> "fuel-refinery";
            case TERROR_COLLECTOR -> "terror-collector";
            case NUTRIENT_DIGESTOR -> "nutrient-digestor";
            case UNRAVELED_DEFENSE_WORKS -> "unraveled-defense-works";
            case PENITENT_WARD_SANCTUM -> "penitent-ward-sanctum";
            case BEGOTTEN_ORGAN_LATTICE -> "begotten-organ-lattice";
            case UNRAVELED_RESILIENCE_GRID -> "resilience-grid";
            case PENITENT_DREAD_WORKS -> "dread-works";
            case BEGOTTEN_INCURSION_ANCHOR -> "incursion-anchor";
            case INFIRMARY -> "infirmary";
            case MONUMENT_GRAVEYARD -> "monument-graveyard";
            default -> null;
        };
    }
    public static int kindForFacility(String facility){
        for(int kind=UNRAVELED_SCRAP_OUTPOST;kind<=MONUMENT_GRAVEYARD;kind++)
            if(java.util.Objects.equals(factionFacility(kind),facility))return kind;
        return -1;
    }
    private static CharacterRoster.Faction facilityFaction(int kind){
        return switch(kind){
            case UNRAVELED_SCRAP_OUTPOST -> CharacterRoster.Faction.THE_UNRAVELED;
            case PENITENT_VOTIVE_ALTAR -> CharacterRoster.Faction.THE_PENITENT;
            case BEGOTTEN_BROOD_NEST,BEGOTTEN_SPORE_BASIN,BEGOTTEN_CHITIN_VAT,BEGOTTEN_MEMBRANE_LAB,
                NUTRIENT_DIGESTOR,BEGOTTEN_ORGAN_LATTICE,BEGOTTEN_INCURSION_ANCHOR ->
                CharacterRoster.Faction.THE_BEGOTTEN;
            case UNRAVELED_MACHINIST_BAY ->
                CharacterRoster.Faction.THE_UNRAVELED;
            case PENITENT_RELIQUARY,PENITENT_CANTOR_DAIS,PENITENT_CHOIR_RELAY,
                TERROR_COLLECTOR,PENITENT_WARD_SANCTUM,PENITENT_DREAD_WORKS ->
                CharacterRoster.Faction.THE_PENITENT;
            case UNRAVELED_PRESSURE_SHOP,UNRAVELED_SENSOR_LAB,UNRAVELED_DEFENSE_WORKS,
                UNRAVELED_RESILIENCE_GRID ->
                CharacterRoster.Faction.THE_UNRAVELED;
            default -> null;
        };
    }
    public static String firstProcess(int kind){
        return switch(kind){
            case UNRAVELED_SCRAP_OUTPOST -> "unraveled-recover-scrap";
            case PENITENT_VOTIVE_ALTAR -> "penitent-weave-ritual";
            case BEGOTTEN_BROOD_NEST -> "begotten-mix-slurry";
            case COOKING_HEARTH -> "split-firewood";
            case FORAGER_GARDEN -> "grow-field-crops";
            case COMPOST_YARD -> "compost-ferment";
            case HERB_PLOT -> "grow-medicinals";
            case CHARCOAL_KILN -> "charcoal-burn";
            case STONE_FURNACE -> "firebrick-batch";
            case FORGE -> "iron-bloom";
            case MATERIALS_RECYCLER -> "sort-mineral-feed";
            case UNRAVELED_MACHINIST_BAY -> "unraveled-make-bearings";
            case PENITENT_RELIQUARY -> "penitent-engrave-reliquary";
            case BEGOTTEN_SPORE_BASIN -> "begotten-culture-spores";
            case METAL_PRESS -> "driveshaft";
            case UNRAVELED_PRESSURE_SHOP -> "unraveled-pressure-vessel";
            case PENITENT_CANTOR_DAIS -> "penitent-cast-censer";
            case BEGOTTEN_CHITIN_VAT -> "begotten-harden-chitin";
            case PRECISION_LATHE -> "copper-wire";
            case UNRAVELED_SENSOR_LAB -> "unraveled-calibrate-sensors";
            case PENITENT_CHOIR_RELAY -> "penitent-score-hymn";
            case BEGOTTEN_MEMBRANE_LAB -> "begotten-grow-membrane";
            case INDUSTRIAL_WORKSHOP -> "precision-feedlines";
            case ASSEMBLY_LINE -> "production-controller";
            case RESEARCH_ARCHIVE -> "chorus-resonance";
            case SECURITY_GRID -> "secure-ammo-cache";
            case TERROR_COLLECTOR -> "bound-liturgy";
            case NUTRIENT_DIGESTOR -> "biomass-feed";
            case UNRAVELED_DEFENSE_WORKS -> "unraveled-defense-scanner";
            case PENITENT_WARD_SANCTUM -> "penitent-sanctify-shell";
            case BEGOTTEN_ORGAN_LATTICE -> "begotten-pulse-organ";
            case UNRAVELED_RESILIENCE_GRID -> "resilience-core";
            case PENITENT_DREAD_WORKS -> "dread-ward";
            case BEGOTTEN_INCURSION_ANCHOR -> "breach-seed";
            default -> null;
        };
    }
    private static Map<SurvivalCrafting.Item,Integer> processInputs(String processId){
        var recipe=CraftingEraRegistry.process(processId);
        EnumMap<SurvivalCrafting.Item,Integer> materials=
            new EnumMap<>(SurvivalCrafting.Item.class);
        for(var item:recipe.inputs().entrySet())
            materials.put(SurvivalCrafting.Item.valueOf(item.getKey()),item.getValue());
        return materials;
    }
    /** New placement requires live, nearby, same-owner prerequisites for every
     * registered facility. Existing facilities load and operate independently
     * of placement validation. */
    private boolean hasRealFacilityDependencies(Player player,int kind,double x,double y){
        var spec=CraftingEraRegistry.facility(factionFacility(kind));
        if(spec==null)return false;
        for(String required:spec.requires()){
            boolean installed=false;
            for(World.Device candidate:world.devices){
                if(candidate.hp<=0||!player.accountKey.equals(candidate.ownerKey)||
                   Math.hypot(candidate.x-x,candidate.y-y)>12)continue;
                if(required.equals(factionFacility(candidate.kind))){
                    installed=true;break;
                }
            }
            if(!installed)return false;
        }
        return true;
    }
    private static Map<SurvivalCrafting.Item,Integer> facilityMaterialCost(int kind){
        String id=factionFacility(kind);
        if(id==null)return Map.of();
        var spec=CraftingEraRegistry.facility(id);
        EnumMap<SurvivalCrafting.Item,Integer> need=
            new EnumMap<>(SurvivalCrafting.Item.class);
        for(var entry:spec.materials().entrySet())
            need.put(SurvivalCrafting.Item.valueOf(entry.getKey()),entry.getValue());
        return need;
    }
    /** Construction may pay a complete blueprint from several physical,
     * nearby owned crates. Factory batch inputs intentionally remain atomic
     * per crate and are not changed by this construction funding rule.
     * The owner, geometry and each available quantity are checked BEFORE
     * committing any debit under the synchronized host build operation. */
    private List<World.Device> fundedFactoryCrates(Player p,double x,double y,int kind){
        Map<SurvivalCrafting.Item,Integer> need=facilityMaterialCost(kind);
        if(need.isEmpty())return List.of();
        List<World.Device> candidates=new ArrayList<>();
        for(World.Device d:world.devices)
            if(d.hp>0&&d.kind==STORAGE_CRATE&&
               p.accountKey.equals(d.ownerKey)&&
               Math.hypot(d.x-x,d.y-y)<=5.5)
                candidates.add(d);
        if(candidates.isEmpty())return List.of();
        for(var material:need.entrySet()){
            long available=0;
            for(World.Device crate:candidates)
                available+=crate.storage.count(material.getKey());
            if(available<material.getValue())return List.of();
        }
        return candidates;
    }
    /** Commissioning a graveyard requires 30 load across actual same-owner
     * bus/generator devices. This temporary probe is never a free world device. */
    private Map<World.Device,Integer> graveyardCommissionPower(Player p,double x,double y){
        World.Device probe=new World.Device(x,y,MONUMENT_GRAVEYARD);
        probe.ownerKey=p.accountKey;
        return ElectricUtility.allocation(world.devices,probe,
            CraftingEraRegistry.facility("monument-graveyard").utilityDemand(),
            Map.of(),Math.max(1,lastUtilityTickMs));
    }
    /** Physical graveyard prerequisite ONLY, not an escrow or item return.
     * The durable item-instance journal, niche reservations and timed recovery
     * channel are separate mandatory requirements before any insured death. */
    public record GraveyardDeathGate(boolean physicalReady,String reason,int monumentIndex){}
    private GraveyardDeathGate inspectGraveyardForDeath(Player p){
        if(p==null||p.dead)return new GraveyardDeathGate(false,"DEAD_OR_MISSING",-1);
        if(p.accountKey==null||!p.accountKey.matches("acct_[a-f0-9]{64}"))
            return new GraveyardDeathGate(false,"AUTHENTICATION_REQUIRED",-1);
        FactionGroups.Crew crew=factions.crewFor(p.accountKey);
        if(crew==null)return new GraveyardDeathGate(false,"CREW_REQUIRED",-1);
        boolean found=false,intact=false;
        for(int i=0;i<world.devices.size();i++){
            World.Device d=world.devices.get(i);
            if(d.kind!=MONUMENT_GRAVEYARD)continue;
            FactionGroups.Crew cryptCrew=factions.crewFor(d.ownerKey);
            if(cryptCrew==null||!crew.id().equals(cryptCrew.id()))continue;
            found=true;
            if(d.hp<=0||world.detailedCity(d.x,d.y)||!world.canWalk(d.x,d.y))
                continue;
            intact=true;
            if(!ElectricUtility.allocation(world.devices,d,
                    CraftingEraRegistry.facility("monument-graveyard").utilityDemand(),
                    Map.of(),Math.max(1,lastUtilityTickMs)).isEmpty())
                return new GraveyardDeathGate(true,
                    "PHYSICAL_READY_ESCROW_JOURNAL_MISSING",i);
        }
        return new GraveyardDeathGate(false,
            !found?"NO_CREW_MONUMENT":!intact?"MONUMENT_DISABLED":"MONUMENT_UNPOWERED",-1);
    }
    /** Read-only host/crew/power check; no electric debit or corpse allocation. */
    public synchronized GraveyardDeathGate graveyardDeathGate(int id){
        return inspectGraveyardForDeath(player(id));
    }
    public record BuildReview(boolean allowed,String reason,int cashCost,int suppliesCost,double x,double y){}
    /** Returns a concrete rejection without mutating inventories. */
    public synchronized BuildReview reviewBuild(int id,int kind){
        Player p=player(id);
        if(p==null||p.dead)return new BuildReview(false,"DEAD_OR_MISSING",0,0,0,0);
        if(!p.onGround())return new BuildReview(false,"NOT_AT_GROUND",0,0,p.x,p.y);
        if(vehicles.carDrivenBy(id)>=0)return new BuildReview(false,"IN_VEHICLE",0,0,0,0);
        if(kind<0||kind>MONUMENT_GRAVEYARD)return new BuildReview(false,"UNKNOWN_STRUCTURE",0,0,0,0);
        int price=kind>=FIELD_FIRE?0:
            kind==CAMP_STAKE?35:kind==0?(p.classId==0?60:100):kind==1?75:kind==2?120:45;
        int supplies=kind>=FIELD_FIRE?0:
            kind==0?3:kind==1?1:kind==2?2:1;
        double x=p.x+Math.cos(p.angle)*1.1,y=p.y+Math.sin(p.angle)*1.1;
        // The current 132x132 arena is an ENTIRE fixed city sector. Player
        // structures are wilderness-only; reject here before any resource debit
        // or spawn/route heuristics. Continental wilderness activation is gated.
        if(world.detailedCity(x,y)&&world.city.worldStructureAt(x,y,.55))
            return new BuildReview(false,"CITY_PROTECTED",price,supplies,x,y);
        if(world.devices.size()>=100)return new BuildReview(false,"BUILD_LIMIT",price,supplies,x,y);
        if(p.cash<price||p.scrap<supplies)return new BuildReview(false,"RESOURCES",price,supplies,x,y);
        if(kind==CAMP_STAKE){
            if(p.survival.count(SurvivalCrafting.Item.TENT_KIT)<1)
                return new BuildReview(false,"REQUIRES_CRAFTED_TENT",price,supplies,x,y);
            for(World.Device existing:world.devices)
                if(existing.kind==CAMP_STAKE&&existing.hp>0&&
                   p.accountKey.equals(existing.ownerKey))
                    return new BuildReview(false,"ALREADY_OWNS_CAMP",price,supplies,x,y);
        }
        if(kind==MONUMENT_GRAVEYARD&&!p.accountKey.startsWith("acct_"))
            return new BuildReview(false,"REQUIRES_AUTHENTICATED_OWNER",price,supplies,x,y);
        if(factionFacility(kind)!=null){
            if(world.detailedCity(x,y))
                return new BuildReview(false,"CITY_PROTECTED",price,supplies,x,y);
            CharacterRoster.Faction needed=facilityFaction(kind);
            if(needed!=null&&factions.faction(p.accountKey)!=needed)
                return new BuildReview(false,"WRONG_FACTION_FACILITY",price,supplies,x,y);
            long ownedKind=world.devices.stream().filter(d->d.hp>0&&d.kind==kind&&
                p.accountKey.equals(d.ownerKey)).count();
            // Incursion's 25-load work requires two individually funded plants.
            if(ownedKind>=(kind==GENERATOR?2:1))
                return new BuildReview(false,"ALREADY_OWNS_FACTION_SITE",price,supplies,x,y);
            if(kind==GENERATOR&&world.devices.stream().anyMatch(d->
                d.hp>0&&d.kind==GENERATOR&&p.accountKey.equals(d.ownerKey)&&
                Math.hypot(d.x-x,d.y-y)<1.0))
                return new BuildReview(false,"GENERATOR_CLEARANCE",price,supplies,x,y);
            boolean ownsCamp=world.devices.stream().anyMatch(d->
                d.hp>0&&d.kind==CAMP_STAKE&&p.accountKey.equals(d.ownerKey)&&
                Math.hypot(x-d.x,y-d.y)<=8);
            if(!ownsCamp)return new BuildReview(false,"REQUIRES_OWN_CAMP",
                price,supplies,x,y);
            if(!hasRealFacilityDependencies(p,kind,x,y))
                return new BuildReview(false,"MISSING_PHYSICAL_PREREQUISITE",
                    price,supplies,x,y);
            if(fundedFactoryCrates(p,x,y,kind).isEmpty())
                return new BuildReview(false,"NEEDS_STOCKED_OWN_CRATE",
                    price,supplies,x,y);
            if(kind==MONUMENT_GRAVEYARD&&
               graveyardCommissionPower(p,x,y).isEmpty())
                return new BuildReview(false,"NEEDS_POWERED_NETWORK",
                    price,supplies,x,y);
        }
        if(kind==STORAGE_CRATE&&world.detailedCity(x,y))
            return new BuildReview(false,"CITY_PROTECTED",price,supplies,x,y);
        if(kind==STORAGE_CRATE&&p.survival.count(SurvivalCrafting.Item.CRATE_KIT)<1)
            return new BuildReview(false,"REQUIRES_CRAFTED_CRATE",price,supplies,x,y);
        if(kind==FIELD_BENCH&&world.detailedCity(x,y))
            return new BuildReview(false,"CITY_PROTECTED",price,supplies,x,y);
        if(kind==FIELD_BENCH&&p.survival.count(SurvivalCrafting.Item.WORKBENCH)<1)
            return new BuildReview(false,"REQUIRES_CRAFTED_WORKBENCH",price,supplies,x,y);
        if(kind==FIELD_FIRE||kind==FIELD_BENCH||kind==STORAGE_CRATE){
            if(kind==FIELD_FIRE&&p.survival.count(SurvivalCrafting.Item.CAMPFIRE)<1)
                return new BuildReview(false,"REQUIRES_CAMPFIRE_KIT",price,supplies,x,y);
            boolean hasCamp=false;
            for(World.Device d:world.devices){
                if(d.hp<=0||!p.accountKey.equals(d.ownerKey))continue;
                if(d.kind==kind&&kind!=STORAGE_CRATE)
                    return new BuildReview(false,
                        kind==FIELD_FIRE?"ALREADY_OWNS_FIRE":"ALREADY_OWNS_BENCH",
                        price,supplies,x,y);
                if(d.kind==CAMP_STAKE&&Math.hypot(d.x-x,d.y-y)<=6)
                    hasCamp=true;
            }
            if(!hasCamp)
                return new BuildReview(false,"REQUIRES_OWN_CAMP",price,supplies,x,y);
            if(kind==STORAGE_CRATE&&world.devices.stream().filter(d->
                d.hp>0&&d.kind==STORAGE_CRATE&&p.accountKey.equals(d.ownerKey)).count()>=3)
                return new BuildReview(false,"CRATE_LIMIT",price,supplies,x,y);
        }
        // Dedicated spawn-clearance feedback takes priority over overlapping world roads.
        for(double[] spawn:world.spawns)
            if(Math.hypot(x-spawn[0],y-spawn[1])<2.0)
                return new BuildReview(false,"SPAWN_CLEARANCE",price,supplies,x,y);
        if(world.worldStructureAt(x,y,.55))
            return new BuildReview(false,"WORLD_STRUCTURE",price,supplies,x,y);
        if(!free(x,y)||!clear(p.x,p.y,x,y))
            return new BuildReview(false,"OBSTRUCTED",price,supplies,x,y);
        for(World.Device d:world.devices)
            if(d.hp>0&&Math.hypot(d.x-x,d.y-y)<1.2)
                return new BuildReview(false,"DEVICE_CLEARANCE",price,supplies,x,y);
        if(kind==BARRICADE&&!routesRemainOpen(x,y))
            return new BuildReview(false,"ROUTE_BLOCKED",price,supplies,x,y);
        return new BuildReview(true,"OK",price,supplies,x,y);
    }
    /**
     * A proposed barricade cannot disconnect any of the three established spawn sectors.
     * Pathfinding reads actual colliders and existing barricades, not a decorative map.
     */
    private boolean routesRemainOpen(double blockX,double blockY){
        final int n=World.SIZE;
        boolean[][] seen=new boolean[n][n];
        ArrayDeque<int[]> pending=new ArrayDeque<>();
        double[] first=world.spawns[0];
        int sx=(int)first[0],sy=(int)first[1];
        pending.add(new int[]{sx,sy});seen[sx][sy]=true;
        int[][] dirs={{1,0},{-1,0},{0,1},{0,-1}};
        while(!pending.isEmpty()){
            int[] pos=pending.removeFirst();
            for(int[] dir:dirs){
                int xx=pos[0]+dir[0],yy=pos[1]+dir[1];
                if(xx<1||yy<1||xx>=n-1||yy>=n-1||seen[xx][yy])continue;
                double cx=xx+.5,cy=yy+.5;
                if(Math.hypot(cx-blockX,cy-blockY)<.72||!free(cx,cy))continue;
                seen[xx][yy]=true;pending.addLast(new int[]{xx,yy});
            }
        }
        for(double[] sector:world.spawns)
            if(!seen[(int)sector[0]][(int)sector[1]])return false;
        return true;
    }
    public record BuildOutcome(boolean built,BuildReview review,int deviceIndex){}
    /** Atomic authoritative validation, inventory debit and structure creation. */
    public synchronized BuildOutcome buildOutcome(int id,int kind){
        BuildReview review=reviewBuild(id,kind);
        if(!review.allowed())return new BuildOutcome(false,review,-1);
        Player p=player(id);
        Map<World.Device,Integer> commissioning=kind==MONUMENT_GRAVEYARD?
            graveyardCommissionPower(p,review.x(),review.y()):Map.of();
        if(kind==MONUMENT_GRAVEYARD&&commissioning.isEmpty())
            throw new IllegalStateException("Verified monument power changed");
        if(kind==CAMP_STAKE&&!p.survival.debit(SurvivalCrafting.Item.TENT_KIT,1))
            throw new IllegalStateException("Camp inventory changed after authoritative preflight");
        if(kind==FIELD_FIRE&&!p.survival.debit(SurvivalCrafting.Item.CAMPFIRE,1))
            throw new IllegalStateException("Fire kit changed after authoritative preflight");
        if(kind==FIELD_BENCH&&!p.survival.debit(SurvivalCrafting.Item.WORKBENCH,1))
            throw new IllegalStateException("Workbench kit changed after authoritative preflight");
        if(kind==STORAGE_CRATE&&!p.survival.debit(SurvivalCrafting.Item.CRATE_KIT,1))
            throw new IllegalStateException("Crate kit changed after authoritative preflight");
        if(factionFacility(kind)!=null){
            List<World.Device> funded=
                fundedFactoryCrates(p,review.x(),review.y(),kind);
            if(funded.isEmpty())
                throw new IllegalStateException("Verified factory funding changed");
            if(!ConstructionFunding.pay(
                    funded.stream().map(d->d.storage).toList(),
                    facilityMaterialCost(kind)))
                throw new IllegalStateException("Preflighted construction stock changed");
        }
        // Only a successful funded monument consumes this real commissioning
        // tick from both charged generators; no power is minted on rejection.
        for(World.Device generator:commissioning.keySet())
            generator.electricMs-=Math.max(1,lastUtilityTickMs);
        p.cash-=review.cashCost();p.scrap-=review.suppliesCost();
        World.Device device=new World.Device(review.x(),review.y(),kind);
        device.ownerId=p.id;
        device.ownerKey=p.accountKey;
        world.devices.add(device);
        return new BuildOutcome(true,review,world.devices.size()-1);
    }
    public synchronized boolean build(int id,int kind){return buildOutcome(id,kind).built();}
    /** The paired checkpoint must observe the salvage debit and carried grant together. */
    synchronized boolean scavenge(int id,int source){
        Player player=players.get(id);
        return player!=null&&!player.dead&&player.onGround()&&
            cityLoot.scavenge(source,player.x,player.y,player.survival);
    }
    /** Commit the source debit, carried grant and progression under the checkpoint monitor. */
    synchronized WorldHarvesting.Harvest harvest(int id,int source){
        Player player=players.get(id);
        var outcome=wilderness().harvest(player,source);
        if(outcome.accepted())player.progression.reward(CharacterProgression.Skill.SCAVENGING,8,clock,3000);
        return outcome;
    }
    /** The paired checkpoint must see either both accounts before a handoff or both after it. */
    synchronized boolean tradeItem(int from,int to,SurvivalCrafting.Item item,int quantity){
        Player giver=players.get(from),receiver=players.get(to);
        return giver!=null&&receiver!=null&&!giver.dead&&!receiver.dead&&
            giver.onGround()&&receiver.onGround()&&cityLoot.trade(giver.survival,
                receiver.survival,item,quantity,giver.x,giver.y,giver.angle,receiver.x,receiver.y);
    }
    synchronized WorldHarvesting wilderness(){
        if(wilderness==null)wilderness=new WorldHarvesting(world);
        return wilderness;
    }
    /** Host-validated material exchange with an actual owned wilderness crate. */
    public synchronized boolean transferCampStock(int id,boolean taking,
                               SurvivalCrafting.Item item,int quantity){
        Player p=players.get(id);
        if(p==null||p.dead||item==null||quantity<1||quantity>CampStockpile.MAX_STACK||
           vehicles.carDrivenBy(id)>=0||p.accountKey==null||
           !p.accountKey.startsWith("acct_"))return false;
        for(World.Device d:world.devices)
            if(d.hp>0&&d.kind==STORAGE_CRATE&&
               p.accountKey.equals(d.ownerKey)&&
               Math.hypot(p.x-d.x,p.y-d.y)<=2.6&&
               world.lineClear(p.x,p.y,d.x,d.y)){
                boolean ok=taking?d.storage.withdraw(p.survival,item,quantity):
                                  d.storage.deposit(p.survival,item,quantity);
                if(ok)breakGrace(p);
                return ok;
            }
        return false;
    }
    public synchronized Map<SurvivalCrafting.Item,Integer> nearbyCampStock(int id){
        Player p=players.get(id);
        if(p==null||p.dead||vehicles.carDrivenBy(id)>=0)return Map.of();
        for(World.Device d:world.devices)
            if(d.hp>0&&d.kind==STORAGE_CRATE&&
               p.accountKey.equals(d.ownerKey)&&
               Math.hypot(p.x-d.x,p.y-d.y)<=2.6&&
               world.lineClear(p.x,p.y,d.x,d.y))
                return d.storage.snapshot();
        return Map.of();
    }
    /** Begin one real faction-only recipe using existing physical crate stock.
     * The order and input debit are both in the world ledger, ensuring a
     * crash cannot independently reissue previously spent materials. */
    public synchronized boolean startFactionBatch(int playerId){
        return startFactionBatch(playerId,null);
    }
    /** Select a concrete registered recipe and matching PHYSICAL facility;
     * the host, not the menu, determines ownership, faction, cost and range. */
    public synchronized boolean startFactionBatch(int playerId,String requestedRecipe){
        Player p=players.get(playerId);
        if(p==null||p.dead||vehicles.carDrivenBy(playerId)>=0||
           !p.accountKey.startsWith("acct_"))return false;
        if(requestedRecipe!=null&&(requestedRecipe.length()>80||
           !requestedRecipe.matches("[a-z0-9-]+")))return false;
        // Match the nearest factory visible in inspectFactory, not an
        // arbitrary historical structure insertion order. Never reorder
        // the durable world list to select an interaction target.
        List<World.Device> candidates=new ArrayList<>(world.devices);
        candidates.sort(Comparator.comparingDouble(d->
            Math.hypot(p.x-d.x,p.y-d.y)));
        for(World.Device device:candidates){
            int kind=device.kind;
            String processId=requestedRecipe==null?firstProcess(kind):requestedRecipe;
            var process=CraftingEraRegistry.process(processId);
            if(device.hp<=0||process==null||
               !process.facility().equals(factionFacility(kind))||
               device.productionActive||
               !p.accountKey.equals(device.ownerKey)||
               (facilityFaction(kind)!=null&&
                factions.faction(p.accountKey)!=facilityFaction(kind))||
               (process.faction()!=CraftingEraRegistry.Faction.ALL&&
                factions.faction(p.accountKey)!=switch(process.faction()){
                    case UNRAVELED -> CharacterRoster.Faction.THE_UNRAVELED;
                    case PENITENT -> CharacterRoster.Faction.THE_PENITENT;
                    case BEGOTTEN -> CharacterRoster.Faction.THE_BEGOTTEN;
                    default -> null;
                })||
               Math.hypot(p.x-device.x,p.y-device.y)>2.6||
               !world.lineClear(p.x,p.y,device.x,device.y))continue;
            Map<SurvivalCrafting.Item,Integer> inputs=processInputs(processId);
            for(World.Device crate:world.devices){
                if(crate.hp<=0||crate.kind!=STORAGE_CRATE||
                   !p.accountKey.equals(crate.ownerKey)||
                   Math.hypot(crate.x-device.x,crate.y-device.y)>5.5)continue;
                if(process.utilityDemand()>0){
                    boolean powered=process.era().ordinal()>=CraftingEraRegistry.Era.ELECTRIC.ordinal()?
                        !ElectricUtility.allocation(world.devices,device,
                            process.utilityDemand(),Map.of(),lastUtilityTickMs).isEmpty():
                        SteamUtility.available(world.devices,device,
                            process.utilityDemand(),Map.of(),lastUtilityTickMs)!=null;
                    if(!powered)continue;
                }
                if(!crate.storage.consume(inputs))continue;
                device.productionMs=0;
                device.productionRecipeId=processId;
                device.productionActive=true;
                breakGrace(p);
                p.progression.reward(CharacterProgression.Skill.ENGINEERING,12,clock,3500);
                return true;
            }
        }
        return false;
    }
    /** A one-slot next E5 work order. Enqueueing never spends ingredients.
     * Only a matched, owned, permanent AUTOMATION-era physical machine can
     * accept a job, and no client can replace an occupied slot. */
    public synchronized boolean programNextAutomation(int playerId,String requested){
        Player p=players.get(playerId);
        if(p==null||p.dead||vehicles.carDrivenBy(playerId)>=0||
           p.accountKey==null||!p.accountKey.startsWith("acct_")||
           requested==null||requested.length()>80)return false;
        boolean cancel=requested.equals("NONE");
        String jobId=AutomationOrders.recipe(requested);
        var job=cancel?null:CraftingEraRegistry.process(jobId);
        if(!cancel&&(job==null||job.era()!=CraftingEraRegistry.Era.AUTOMATION||
            !jobId.matches("[a-z0-9-]+")||job.utilityDemand()<1))
            return false;
        List<World.Device> candidates=new ArrayList<>(world.devices);
        candidates.sort(Comparator.comparingDouble(d->
            Math.hypot(p.x-d.x,p.y-d.y)));
        for(World.Device device:candidates){
            if(device.hp<=0||!p.accountKey.equals(device.ownerKey)||
               Math.hypot(p.x-device.x,p.y-device.y)>2.6||
               !world.lineClear(p.x,p.y,device.x,device.y))continue;
            String station=factionFacility(device.kind);
            var spec=CraftingEraRegistry.facility(station);
            if(spec==null||spec.era()!=CraftingEraRegistry.Era.AUTOMATION||
               (facilityFaction(device.kind)!=null&&
                factions.faction(p.accountKey)!=facilityFaction(device.kind)))continue;
            if(cancel){
                if(device.queuedRecipeId.isEmpty())continue;
                device.queuedRecipeId="";
            }else{
                if(!device.queuedRecipeId.isEmpty()||!job.facility().equals(station)||
                   (job.faction()!=CraftingEraRegistry.Faction.ALL&&
                    factions.faction(p.accountKey)!=switch(job.faction()){
                        case UNRAVELED -> CharacterRoster.Faction.THE_UNRAVELED;
                        case PENITENT -> CharacterRoster.Faction.THE_PENITENT;
                        case BEGOTTEN -> CharacterRoster.Faction.THE_BEGOTTEN;
                        default -> null;
                    }))continue;
                device.queuedRecipeId=requested;
            }
            breakGrace(p);
            return true;
        }
        return false;
    }
    /** Queued E5 work requires power LEFT after already-operating factories,
     * conveyors and sorters. Reservation is per host tick and per generator.
     * Never debit a queued recipe merely because an overloaded grid exists. */
    private void advanceQueuedAutomation(Map<World.Device,Integer> allocated,long ms){
        for(World.Device d:fairGridOrder(dev->!dev.productionActive&&
                !dev.queuedRecipeId.isEmpty())){
            if(d.hp<=0||d.productionActive||d.queuedRecipeId.isEmpty())continue;
            var recipe=CraftingEraRegistry.process(AutomationOrders.recipe(d.queuedRecipeId));
            if(recipe==null||recipe.era()!=CraftingEraRegistry.Era.AUTOMATION||
               !recipe.facility().equals(factionFacility(d.kind))||
               d.ownerKey==null)continue;
            d.factoryHold="";
            if((d.kind==PENITENT_WARD_SANCTUM||d.kind==TERROR_COLLECTOR)&&
               liturgicalWitnesses(d)==0){
                d.factoryHold="WAIT_WITNESS";
                continue;
            }
            Map<World.Device,Integer> sources=ElectricUtility.allocation(world.devices,d,
                recipe.utilityDemand(),allocated,ms);
            if(sources.isEmpty()){
                d.factoryHold=ElectricUtility.allocation(world.devices,d,
                    recipe.utilityDemand(),Map.of(),ms).isEmpty()?
                    "WAIT_POWER":"WAIT_CAPACITY";
                continue;
            }
            var inputs=processInputs(recipe.id());
            boolean paid=false;
            for(World.Device crate:world.devices){
                if(crate.hp<=0||crate.kind!=STORAGE_CRATE||
                   !d.ownerKey.equals(crate.ownerKey)||
                   Math.hypot(crate.x-d.x,crate.y-d.y)>5.5||
                   !crate.storage.consume(inputs))continue;
                d.productionActive=true;
                d.productionMs=0;
                d.productionRecipeId=recipe.id();
                // A repeat order remains an unpaid intention: every next
                // cycle must independently obtain genuine ingredients/power.
                if(!AutomationOrders.repeating(d.queuedRecipeId))
                    d.queuedRecipeId="";
                for(var source:sources.entrySet())
                    allocated.merge(source.getKey(),source.getValue(),Integer::sum);
                paid=true;
                break;
            }
            if(!paid)d.factoryHold=missingFactoryInputs(d,inputs);
        }
    }
    /** Legacy two-field commands retain historical west-to-east direction. */
    public synchronized boolean programConveyor(int id,String itemName){
        return programConveyor(id,itemName,false);
    }
    /** A physically owned belt can reverse direction but never select remote
     * warehouses or bypass the sender/receiver capacity checks. */
    public synchronized boolean programConveyor(int id,String itemName,boolean reverse){
        Player p=players.get(id);
        if(p==null||p.dead||vehicles.carDrivenBy(id)>=0||
           p.accountKey==null||!p.accountKey.startsWith("acct_")||
           itemName==null||itemName.length()>80)return false;
        boolean auto=itemName.equals("AUTO");
        SurvivalCrafting.Item item=null;
        if(!auto&&!itemName.equals("NONE"))try{
            item=SurvivalCrafting.Item.valueOf(itemName);
        }catch(IllegalArgumentException invalid){return false;}
        for(World.Device conveyor:world.devices){
            if(conveyor.kind!=CONVEYOR_LINE||conveyor.hp<=0||
               !p.accountKey.equals(conveyor.ownerKey)||
               Math.hypot(p.x-conveyor.x,p.y-conveyor.y)>2.6||
               !world.lineClear(p.x,p.y,conveyor.x,conveyor.y))continue;
            if((item!=null||auto)&&
               ConveyorLogistics.between(conveyor,world.devices)==null)
                return false;
            conveyor.routeItem=auto?"AUTO":item==null?"":item.name();
            conveyor.routeReverse=(auto||item!=null)&&reverse;
            conveyor.routeMs=0;
            breakGrace(p);return true;
        }
        return false;
    }
    /** Fair grid order is derived from the simulation clock, not client
     * input, and never changes the canonical durable device list. Every
     * ten-second power epoch rotates priority among actual contenders. */
    private List<World.Device> fairGridOrder(
            java.util.function.Predicate<World.Device> eligible){
        List<World.Device> ordered=new ArrayList<>();
        for(World.Device d:world.devices)if(eligible.test(d))ordered.add(d);
        if(ordered.size()>1)
            Collections.rotate(ordered,
                -(int)(Math.max(0,clock-1)/10_000L%ordered.size()));
        return ordered;
    }
    private boolean beltPriorityWindow(){
        // Five uninterrupted seconds on alternating 10-second periods allow
        // a paid TICK_MS conveyor receipt even under saturated factory load.
        return (Math.max(0,clock-1)/5_000L)%2L==0L;
    }
    /** Supply is physically routed once per host tick, not generated from a
     * recipe descriptor. Competing powered machines share boiler capacity. */
    private void advanceFactoryUtilities(long ms){
        Map<World.Device,Integer> demand=new IdentityHashMap<>();
        Map<World.Device,Integer> electricDraw=new IdentityHashMap<>();
        boolean beltFirst=beltPriorityWindow();
        if(beltFirst)advanceConveyors(ms,electricDraw);
        for(World.Device d:fairGridOrder(dev->dev.productionActive)){
            if(d.hp<=0||!d.productionActive)continue;
            d.factoryHold="";
            var recipe=CraftingEraRegistry.process(d.productionRecipeId);
            if(recipe==null)continue;
            long needMs=recipe.seconds()*1000L;
            // A Penitent cantor dais does not spend pressurized steam on a
            // ritual when no allied witness is present to perform it.
            if((d.kind==PENITENT_CANTOR_DAIS||d.kind==PENITENT_CHOIR_RELAY||
                d.kind==PENITENT_WARD_SANCTUM||d.kind==TERROR_COLLECTOR)&&
               liturgicalWitnesses(d)==0&&d.productionMs<needMs){
                d.factoryHold="WAIT_WITNESS";
                continue;
            }
            if(recipe.era().ordinal()>=CraftingEraRegistry.Era.ELECTRIC.ordinal()&&
               recipe.utilityDemand()>0&&d.productionMs<needMs){
                Map<World.Device,Integer> sources=ElectricUtility.allocation(world.devices,d,
                    recipe.utilityDemand(),electricDraw,ms);
                if(sources.isEmpty()){
                    d.factoryHold=ElectricUtility.allocation(world.devices,d,
                        recipe.utilityDemand(),Map.of(),ms).isEmpty()?
                        "WAIT_POWER":"WAIT_CAPACITY";
                    continue;
                }
                for(var source:sources.entrySet())
                    electricDraw.merge(source.getKey(),source.getValue(),Integer::sum);
                advanceFactionBatch(d,ms);
            }else if(recipe.utilityDemand()>0&&d.productionMs<needMs){
                World.Device boiler=SteamUtility.available(world.devices,d,
                    recipe.utilityDemand(),demand,ms);
                if(boiler==null){
                    d.factoryHold=SteamUtility.available(world.devices,d,
                        recipe.utilityDemand(),Map.of(),ms)==null?
                        "WAIT_STEAM":"WAIT_CAPACITY";
                    continue;
                }
                demand.merge(boiler,recipe.utilityDemand(),Integer::sum);
                advanceFactionBatch(d,ms);
            }else advanceFactionBatch(d,ms);
        }
        for(World.Device boiler:demand.keySet())
            boiler.steamMs=Math.max(0,boiler.steamMs-ms);
        if(!beltFirst)advanceConveyors(ms,electricDraw);
        // Unpaid E5 work may use only power LEFT after paid active factories
        // and physical transport. Its launch never advances process time.
        advanceQueuedAutomation(new IdentityHashMap<>(electricDraw),ms);
        for(World.Device generator:electricDraw.keySet())
            generator.electricMs=Math.max(0,generator.electricMs-ms);
    }
    /** A physical belt pays one full electric tick before any movement.
     * Powered belts rotate priority with competing manufacturers. */
    private void advanceConveyors(long ms,Map<World.Device,Integer> electricDraw){
        for(World.Device conveyor:fairGridOrder(dev->dev.kind==CONVEYOR_LINE)){
            conveyor.factoryHold="";
            if(conveyor.kind!=CONVEYOR_LINE||conveyor.hp<=0||
               conveyor.routeItem.isEmpty())continue;
            boolean automatic=conveyor.routeItem.equals("AUTO");
            var plan=automatic?ConveyorLogistics.autoInput(conveyor,world.devices):null;
            SurvivalCrafting.Item item=automatic?
                (plan==null?null:plan.item()):
                SurvivalCrafting.Item.valueOf(conveyor.routeItem);
            var route=automatic?
                (plan==null?null:plan.route()):
                ConveyorLogistics.between(conveyor,world.devices);
            if(!ConveyorLogistics.ready(route,item))continue;
            boolean sorted=ConveyorLogistics.sorted(conveyor,world.devices);
            int beltLoad=sorted?ConveyorLogistics.SORTED_DEMAND:ConveyorLogistics.DEMAND;
            World.Device power=ElectricUtility.available(world.devices,conveyor,
                beltLoad,electricDraw,ms);
            if(power==null){
                conveyor.factoryHold=ElectricUtility.available(world.devices,conveyor,
                    beltLoad,Map.of(),ms)==null?"WAIT_POWER":"WAIT_CAPACITY";
                continue;
            }
            electricDraw.merge(power,beltLoad,Integer::sum);
            conveyor.routeMs=Math.min(ConveyorLogistics.TICK_MS,conveyor.routeMs+ms);
            if(conveyor.routeMs>=ConveyorLogistics.TICK_MS){
                if(ConveyorLogistics.moveOne(route,item)){
                    // Additional throughput is paid by a real powered sorter,
                    // and never overfills the receiving warehouse.
                    if(sorted){
                        // Re-evaluate the true remaining factory shortage
                        // after the first delivery. Never flood a staging crate
                        // past its pending job's required quantities.
                        if(automatic){
                            var next=ConveyorLogistics.autoInput(conveyor,world.devices);
                            if(next!=null)ConveyorLogistics.moveOne(next.route(),next.item());
                        }else ConveyorLogistics.moveOne(route,item);
                    }
                    conveyor.routeMs=0;
                }
            }
        }
    }
    /** Refuel a real boiler at the player's own camp; fuel is consumed from
     * an owned nearby fixed crate and is never a temporary field deployable. */
    public synchronized boolean fireSteamBoiler(int playerId){
        Player p=players.get(playerId);
        if(p==null||p.dead||vehicles.carDrivenBy(playerId)>=0||
           p.accountKey==null||!p.accountKey.startsWith("acct_"))return false;
        for(World.Device boiler:world.devices){
            if(boiler.hp<=0||boiler.kind!=STEAM_BOILER||
               !p.accountKey.equals(boiler.ownerKey)||
               Math.hypot(p.x-boiler.x,p.y-boiler.y)>2.6||
               !world.lineClear(p.x,p.y,boiler.x,boiler.y)||
               boiler.steamMs>SteamUtility.MAX_CHARGE_MS/2)continue;
            for(World.Device crate:world.devices){
                if(crate.hp<=0||crate.kind!=STORAGE_CRATE||
                   !p.accountKey.equals(crate.ownerKey)||
                   Math.hypot(crate.x-boiler.x,crate.y-boiler.y)>5.5)continue;
                if(!crate.storage.consume(SteamUtility.FUEL))continue;
                boiler.steamMs=Math.min(SteamUtility.MAX_CHARGE_MS,
                    boiler.steamMs+SteamUtility.MAX_CHARGE_MS);
                breakGrace(p);
                return true;
            }
        }
        return false;
    }
    /** Steam-driven generator consumes real stored fuel and pressurized steam. */
    public synchronized boolean chargeGenerator(int playerId){
        Player p=players.get(playerId);
        if(p==null||p.dead||vehicles.carDrivenBy(playerId)>=0||
           p.accountKey==null||!p.accountKey.startsWith("acct_"))return false;
        for(World.Device generator:world.devices){
            if(generator.kind!=GENERATOR||generator.hp<=0||
               !p.accountKey.equals(generator.ownerKey)||
               Math.hypot(p.x-generator.x,p.y-generator.y)>2.6||
               !world.lineClear(p.x,p.y,generator.x,generator.y)||
               generator.electricMs>ElectricUtility.MAX_CHARGE_MS/2)continue;
            World.Device boiler=ElectricUtility.turbineSource(world.devices,generator);
            if(boiler==null)continue;
            for(World.Device crate:world.devices){
                if(crate.hp<=0||crate.kind!=STORAGE_CRATE||
                   !p.accountKey.equals(crate.ownerKey)||
                   Math.hypot(crate.x-generator.x,crate.y-generator.y)>5.5)continue;
                if(!crate.storage.consume(ElectricUtility.FUEL))continue;
                boiler.steamMs-=ElectricUtility.STEAM_STARTUP_MS;
                generator.electricMs=Math.min(ElectricUtility.MAX_CHARGE_MS,
                    generator.electricMs+ElectricUtility.MAX_CHARGE_MS);
                breakGrace(p);return true;
            }
        }
        return false;
    }
    /** Penitent rites are participant-operated spiritual manufacturing,
     * not unattended motors that consume heat in an empty building. */
    private int liturgicalWitnesses(World.Device device){
        int count=0;
        for(Player p:players.values()){
            if(!p.dead&&factions.faction(p.accountKey)==
               CharacterRoster.Faction.THE_PENITENT&&
               factions.allied(p.accountKey,device.ownerKey)&&
               Math.hypot(p.x-device.x,p.y-device.y)<=3.5&&
               world.lineClear(p.x,p.y,device.x,device.y))count++;
        }
        return Math.min(3,count);
    }
    /** Distinct manufacturing logic runs after actual steam distribution. */
    private void advanceFactionBatch(World.Device device,long ms){
        if(device.hp<=0||!device.productionActive)return;
        String id=device.productionRecipeId;
        var process=CraftingEraRegistry.process(id);
        if(process==null||!process.facility().equals(factionFacility(device.kind)))
            throw new IllegalStateException("Invalid faction work order on world device");
        long required=process.seconds()*1000L;
        long gain=switch(device.kind){
            case PENITENT_VOTIVE_ALTAR,PENITENT_RELIQUARY,PENITENT_CANTOR_DAIS,PENITENT_CHOIR_RELAY,
                 PENITENT_WARD_SANCTUM,TERROR_COLLECTOR ->
                ms*liturgicalWitnesses(device); // no rite without a present choir
            // All other salvage and cultivation equipment has a physical
            // stocked facility and independently registered batch ingredients.
            // Purely Begotten and Unraveled sites run unattended, while rites
            // remain witness-dependent even at the higher tier.
            default -> ms;
        };
        device.productionMs=Math.min(required,device.productionMs+gain);
        if(device.productionMs<required)return;
        SurvivalCrafting.Item item=SurvivalCrafting.Item.valueOf(process.output());
        World.Device crate=ConveyorLogistics.outputCrate(device,item,
            process.quantity(),world.devices);
        if(crate!=null){
            if(!crate.storage.delivered(item,process.quantity()))
                throw new IllegalStateException("Preflighted factory output crate capacity changed");
            device.productionActive=false;
            device.productionRecipeId="";
            device.productionMs=0;
            device.productionCompleted++;
            return;
        }
        // The paid output remains on this machine until a real crate accepts it.
        device.factoryHold="WAIT_OUTPUT";
    }

    /** Read-only host inspection of the closest AUTHORIZED physical conveyor.
     * No remote player coordinates, other owners' crates, or fabricated
     * destination amounts are exposed by the LAN response. */
    public record ConveyorInspection(String mode,String direction,String state,
            String detail,long elapsed,long duration,int load,int source,int space){
        public String wire(){
            return mode+"|"+direction+"|"+state+"|"+detail+"|"+
                elapsed+"|"+duration+"|"+load+"|"+source+"|"+space;
        }
        public static ConveyorInspection unavailable(){
            return new ConveyorInspection("-","-","NO_OWN_CONVEYOR","-",0,0,0,0,0);
        }
    }
    public synchronized ConveyorInspection inspectConveyor(int playerId){
        Player p=players.get(playerId);
        if(p==null||p.dead||p.accountKey==null||
           !p.accountKey.startsWith("acct_")||
           vehicles.carDrivenBy(playerId)>=0)return ConveyorInspection.unavailable();
        World.Device belt=null;
        double closest=Double.MAX_VALUE;
        for(World.Device d:world.devices){
            if(d.hp<=0||d.kind!=CONVEYOR_LINE||
               !p.accountKey.equals(d.ownerKey))continue;
            double distance=Math.hypot(p.x-d.x,p.y-d.y);
            if(distance>3||distance>=closest||
               !world.lineClear(p.x,p.y,d.x,d.y))continue;
            belt=d;closest=distance;
        }
        if(belt==null)return ConveyorInspection.unavailable();
        return inspectConveyorDevice(belt);
    }
    private ConveyorInspection inspectConveyorDevice(World.Device belt){
        String direction=belt.routeReverse?"EAST_TO_WEST":"WEST_TO_EAST";
        String mode=belt.routeItem.isEmpty()?"NONE":belt.routeItem;
        int load=ConveyorLogistics.sorted(belt,world.devices)?
            ConveyorLogistics.SORTED_DEMAND:ConveyorLogistics.DEMAND;
        String state="DISABLED",detail="-";
        int stock=0,space=0;
        if(!belt.routeItem.isEmpty()){
            boolean automatic=belt.routeItem.equals("AUTO");
            var plan=automatic?ConveyorLogistics.autoInput(belt,world.devices):null;
            var route=automatic?
                (plan==null?null:plan.route()):
                ConveyorLogistics.between(belt,world.devices);
            var item=automatic?(plan==null?null:plan.item()):
                SurvivalCrafting.Item.valueOf(belt.routeItem);
            if(route==null||item==null){
                state=automatic?"WAIT_DEMAND":"WAIT_ROUTE";
                detail=automatic?ConveyorLogistics.autoBlockage(belt,world.devices):"-";
                if(automatic&&!detail.equals("-")&&!detail.equals("NO_QUEUE")){
                    if(detail.startsWith("MISSING_"))state="WAIT_INPUT";
                    else if(detail.equals("FULL_RECEIVER"))state="WAIT_STORAGE";
                    else if(detail.equals("NO_RECEIVER")||detail.equals("NO_ROUTE"))
                        state="WAIT_ROUTE";
                }
            }else{
                stock=route.source().storage.count(item);
                space=CampStockpile.MAX_UNITS-route.destination().storage.units();
                detail=item.name();
                if(stock==0)state="WAIT_INPUT";
                else if(!route.destination().storage.canAdd(item,1))
                    state="WAIT_STORAGE";
                else if(ElectricUtility.available(world.devices,belt,load,
                    Map.of(),lastUtilityTickMs)==null)
                    state="WAIT_POWER";
                else if(belt.factoryHold.equals("WAIT_CAPACITY"))
                    state="WAIT_CAPACITY";
                else state=belt.routeMs>0?"MOVING":"READY";
            }
        }
        return new ConveyorInspection(mode,direction,state,detail,belt.routeMs,
            ConveyorLogistics.TICK_MS,load,stock,space);
    }
    /** Diagnostic data is generated exclusively from the host's physical
     * machines and stock. A remote client never enumerates another account's
     * factories or probes a device beyond the ordinary interaction radius. */
    public record FactoryInspection(String facility,String recipe,String state,
                                    String detail,long elapsed,long duration,
                                    int completed,String next){
        public String wire(){
            return facility+"|"+recipe+"|"+state+"|"+detail+"|"+
                elapsed+"|"+duration+"|"+completed+"|"+next;
        }
        public static FactoryInspection unavailable(){
            return new FactoryInspection("-","-","NO_OWN_WORKSITE","-",0,0,0,"-");
        }
    }
    private String missingFactoryInputs(World.Device machine,
            Map<SurvivalCrafting.Item,Integer> costs){
        List<World.Device> crates=new ArrayList<>();
        for(World.Device crate:world.devices)
            if(crate.hp>0&&crate.kind==STORAGE_CRATE&&
               machine.ownerKey!=null&&machine.ownerKey.equals(crate.ownerKey)&&
               Math.hypot(crate.x-machine.x,crate.y-machine.y)<=5.5)
                crates.add(crate);
        if(crates.isEmpty())return "WAIT_STORAGE";
        for(World.Device crate:crates){
            boolean sufficient=true;
            for(var cost:costs.entrySet())
                if(crate.storage.count(cost.getKey())<cost.getValue()){
                    sufficient=false;break;
                }
            if(sufficient)return "READY";
        }
        List<SurvivalCrafting.Item> items=new ArrayList<>(costs.keySet());
        items.sort(Comparator.comparing(Enum::name));
        for(var item:items){
            int total=0;
            for(World.Device crate:crates)total+=crate.storage.count(item);
            if(total<costs.get(item))return "WAIT_INPUT_"+item.name()+"_"+(costs.get(item)-total);
        }
        return "WAIT_COMBINE"; // distributed stock cannot pay one atomic batch
    }
    private boolean factoryWitnessRequired(World.Device d){
        return d.kind==PENITENT_VOTIVE_ALTAR||d.kind==PENITENT_RELIQUARY||
            d.kind==PENITENT_CANTOR_DAIS||d.kind==PENITENT_CHOIR_RELAY||
            d.kind==PENITENT_WARD_SANCTUM||d.kind==TERROR_COLLECTOR;
    }
    private String currentFactoryHold(World.Device d,
            CraftingEraRegistry.Process job,boolean queued){
        if(factoryWitnessRequired(d)&&liturgicalWitnesses(d)==0)
            return "WAIT_WITNESS";
        if(job.utilityDemand()>0){
            boolean electric=job.era().ordinal()>=
                CraftingEraRegistry.Era.ELECTRIC.ordinal();
            boolean on=electric?
                !ElectricUtility.allocation(world.devices,d,job.utilityDemand(),
                    Map.of(),lastUtilityTickMs).isEmpty():
                SteamUtility.available(world.devices,d,job.utilityDemand(),
                    Map.of(),lastUtilityTickMs)!=null;
            if(!on)return electric?"WAIT_POWER":"WAIT_STEAM";
        }
        if(d.factoryHold.equals("WAIT_CAPACITY"))return "WAIT_CAPACITY";
        if(queued)return missingFactoryInputs(d,processInputs(job.id()));
        return "RUNNING";
    }
    public synchronized FactoryInspection inspectFactory(int playerId){
        Player p=players.get(playerId);
        if(p==null||p.dead||p.accountKey==null||
           !p.accountKey.startsWith("acct_")||
           vehicles.carDrivenBy(playerId)>=0)return FactoryInspection.unavailable();
        World.Device nearest=null;
        double best=Double.MAX_VALUE;
        for(World.Device d:world.devices){
            if(d.hp<=0||firstProcess(d.kind)==null||
               !p.accountKey.equals(d.ownerKey))continue;
            double distance=Math.hypot(p.x-d.x,p.y-d.y);
            if(distance>3.0||distance>=best||
               !world.lineClear(p.x,p.y,d.x,d.y))continue;
            nearest=d;best=distance;
        }
        if(nearest==null)return FactoryInspection.unavailable();
        return inspectFactoryDevice(nearest);
    }
    private FactoryInspection inspectFactoryDevice(World.Device d){
        String facility=factionFacility(d.kind);
        String next=d.queuedRecipeId.isEmpty()?"-":
            AutomationOrders.repeating(d.queuedRecipeId)?
                "REPEAT_"+AutomationOrders.recipe(d.queuedRecipeId):d.queuedRecipeId;
        if(d.productionActive){
            var job=CraftingEraRegistry.process(d.productionRecipeId);
            if(job==null)return FactoryInspection.unavailable();
            long duration=job.seconds();
            String state;
            if(d.productionMs>=duration*1000L){
                SurvivalCrafting.Item output=SurvivalCrafting.Item.valueOf(job.output());
                boolean deliverable=false;
                for(World.Device crate:world.devices)
                    if(crate.hp>0&&crate.kind==STORAGE_CRATE&&
                       d.ownerKey.equals(crate.ownerKey)&&
                       Math.hypot(d.x-crate.x,d.y-crate.y)<=5.5&&
                       crate.storage.canAdd(output,job.quantity())){
                        deliverable=true;break;
                    }
                state=deliverable?"DELIVERING":"WAIT_OUTPUT";
            }else state=currentFactoryHold(d,job,false);
            String detail=state.equals("WAIT_OUTPUT")?
                job.output()+"_"+job.quantity():"-";
            return new FactoryInspection(facility,job.id(),state,detail,
                d.productionMs/1000L,duration,d.productionCompleted,next);
        }
        if(!d.queuedRecipeId.isEmpty()){
            var job=CraftingEraRegistry.process(AutomationOrders.recipe(d.queuedRecipeId));
            if(job==null)return FactoryInspection.unavailable();
            String state=currentFactoryHold(d,job,true),detail="-";
            if(state.startsWith("WAIT_INPUT_")){
                detail=state.substring("WAIT_INPUT_".length());
                state="WAIT_INPUT";
            }
            return new FactoryInspection(facility,job.id(),state,detail,
                0,job.seconds(),d.productionCompleted,next);
        }
        return new FactoryInspection(facility,"-","IDLE","-",
            0,0,d.productionCompleted,"-");
    }
    /** Paginated snapshot of every LIVE production worksite or conveyor owned
     * by this account. Unlike local inspection it is intentionally accessible
     * from an owned settlement anywhere in the world, but cannot control a
     * distant machine. No faction-allied or other account stock is exposed. */
    public static final int OVERVIEW_PAGE_SIZE=4;
    public record ProductionEntry(int index,String facility,String recipe,
            String state,String detail,String next,int completed,String remedy){}
    public record ProductionOverview(int page,int total,List<ProductionEntry> entries){
        public String wire(){
            StringBuilder out=new StringBuilder(page+"|"+total+"|"+entries.size());
            for(ProductionEntry e:entries){
                out.append('|').append(e.index()).append('|').append(e.facility())
                    .append('|').append(e.recipe()).append('|').append(e.state())
                    .append('|').append(e.detail()).append('|').append(e.next())
                    .append('|').append(e.completed()).append('|').append(e.remedy());
            }
            return out.toString();
        }
        public static ProductionOverview unavailable(int page){
            return new ProductionOverview(page,0,List.of());
        }
    }
    /** Locate real owner-only source inventory without moving a single unit.
     * Inventory outside the five-and-a-half-unit payment radius cannot pay
     * an atomic recipe until the player physically transfers it. */
    private String factoryInputRemedy(World.Device d,String detail){
        int split=detail.lastIndexOf('_');
        if(split<1)return "STOCK_REQUIRED_INPUT_NEAR_SITE";
        SurvivalCrafting.Item item;
        int missing;
        try{
            item=SurvivalCrafting.Item.valueOf(detail.substring(0,split));
            missing=Integer.parseInt(detail.substring(split+1));
        }catch(IllegalArgumentException e){
            return "STOCK_REQUIRED_INPUT_NEAR_SITE";
        }
        if(missing<1)return "STOCK_REQUIRED_INPUT_NEAR_SITE";
        // A remotely held item is not transferable into a packed worksite.
        // Diagnose the real destination capacity before proposing hauling
        // or a powered AUTO transfer that cannot move even one item.
        boolean receivingSpace=false;
        for(World.Device crate:world.devices)
            if(crate.hp>0&&crate.kind==STORAGE_CRATE&&
               d.ownerKey.equals(crate.ownerKey)&&
               Math.hypot(crate.x-d.x,crate.y-d.y)<=5.5&&
               crate.storage.canAdd(item,1)){
                receivingSpace=true;break;
            }
        if(!receivingSpace)return "FREE_NEARBY_INPUT_CRATE_SPACE";
        // A genuinely programmed and routed AUTO belt can be the immediate
        // recovery path. Verify both the deficit item and the actual receiving
        // crate instead of guessing that any nearby belt will supply the job.
        for(int i=0;i<world.devices.size();i++){
            World.Device belt=world.devices.get(i);
            if(belt.hp<=0||belt.kind!=CONVEYOR_LINE||
               !"AUTO".equals(belt.routeItem)||
               !d.ownerKey.equals(belt.ownerKey))continue;
            var transfer=ConveyorLogistics.autoInput(belt,world.devices);
            if(transfer==null||transfer.item()!=item||
               Math.hypot(transfer.route().destination().x-d.x,
                          transfer.route().destination().y-d.y)>5.5)continue;
            int load=ConveyorLogistics.sorted(belt,world.devices)?
                ConveyorLogistics.SORTED_DEMAND:ConveyorLogistics.DEMAND;
            return ElectricUtility.available(world.devices,belt,load,
                Map.of(),lastUtilityTickMs)!=null?
                "AUTO_FEED_VIA_CONVEYOR_"+i:
                "RESTORE_AUTO_CONVEYOR_POWER_"+i;
        }
        int source=-1,units=0;
        for(int i=0;i<world.devices.size();i++){
            World.Device crate=world.devices.get(i);
            if(crate.hp<=0||crate.kind!=STORAGE_CRATE||
               !d.ownerKey.equals(crate.ownerKey)||
               Math.hypot(crate.x-d.x,crate.y-d.y)<=5.5)continue;
            int available=crate.storage.count(item);
            if(available>units){source=i;units=available;}
        }
        if(source>=0)return (units>=missing?
            "TRANSFER_FROM_CRATE_":"PARTIAL_INPUT_AT_CRATE_")+source;
        return "STOCK_REQUIRED_INPUT_NEAR_SITE";
    }
    /** Read-only recovery guidance derived strictly from the live worksite.
     * No resource, energy, queue or inventory mutations are permitted here. */
    private String productionRemedy(World.Device d,String state,String detail){
        boolean conveyor=d.kind==CONVEYOR_LINE;
        return switch(state){
            case "WAIT_INPUT" -> conveyor?"STOCK_CONVEYOR_SOURCE_CRATE":
                factoryInputRemedy(d,detail);
            case "WAIT_COMBINE" -> "COMBINE_ALL_INGREDIENTS_IN_ONE_CRATE";
            case "WAIT_STORAGE" -> conveyor?"FREE_RECEIVING_CRATE_SPACE":
                "PLACE_OWNED_INPUT_CRATE_NEAR_SITE";
            case "WAIT_OUTPUT" -> {
                boolean hasCrate=false;
                for(World.Device crate:world.devices)
                    if(crate.hp>0&&crate.kind==STORAGE_CRATE&&
                       d.ownerKey.equals(crate.ownerKey)&&
                       Math.hypot(d.x-crate.x,d.y-crate.y)<=5.5){
                        hasCrate=true;break;
                    }
                yield hasCrate?"FREE_NEARBY_OUTPUT_CRATE_SPACE":
                    "PLACE_OWNED_OUTPUT_CRATE_NEAR_SITE";
            }
            case "WAIT_WITNESS" -> "BRING_PENITENT_WITNESS_TO_SITE";
            case "WAIT_POWER" -> "RESTORE_ELECTRIC_SUPPLY";
            case "WAIT_STEAM" -> "SUPPLY_PRESSURIZED_STEAM";
            case "WAIT_CAPACITY" -> conveyor?"FREE_ELECTRIC_GRID_CAPACITY":
                "FREE_SHARED_UTILITY_CAPACITY";
            case "WAIT_ROUTE" -> detail.equals("NO_RECEIVER")?
                "PLACE_OWNED_RECEIVING_CRATE":"CHECK_CONVEYOR_CRATE_ROUTE";
            case "WAIT_DEMAND" -> detail.equals("NO_DEFICIT")?
                "NO_QUEUED_INPUT_DEFICIT":"QUEUE_AUTOMATION_RECIPE";
            case "DISABLED" -> "PROGRAM_CONVEYOR_ROUTE_LOCALLY";
            case "IDLE" -> "PROGRAM_WORKSITE_LOCALLY";
            default -> "-";
        };
    }
    public synchronized ProductionOverview productionOverview(int playerId,int page){
        if(page<0||page>10_000)return ProductionOverview.unavailable(0);
        Player p=players.get(playerId);
        if(p==null||p.dead||p.accountKey==null||
           !p.accountKey.startsWith("acct_")||
           vehicles.carDrivenBy(playerId)>=0)
            return ProductionOverview.unavailable(page);
        List<ProductionEntry> entries=new ArrayList<>();
        int total=0,start=page*OVERVIEW_PAGE_SIZE;
        for(int i=0;i<world.devices.size();i++){
            World.Device d=world.devices.get(i);
            if(d.hp<=0||!p.accountKey.equals(d.ownerKey)||
               (d.kind!=CONVEYOR_LINE&&firstProcess(d.kind)==null))continue;
            if(total>=start&&entries.size()<OVERVIEW_PAGE_SIZE){
                if(d.kind==CONVEYOR_LINE){
                    ConveyorInspection status=inspectConveyorDevice(d);
                    entries.add(new ProductionEntry(i,"CONVEYOR_LINE",
                        status.mode(),status.state(),status.detail(),"-",0,
                        productionRemedy(d,status.state(),status.detail())));
                }else{
                    FactoryInspection status=inspectFactoryDevice(d);
                    entries.add(new ProductionEntry(i,status.facility(),
                        status.recipe(),status.state(),status.detail(),
                        status.next(),status.completed(),
                        productionRemedy(d,status.state(),status.detail())));
                }
            }
            total++;
        }
        return new ProductionOverview(page,total,List.copyOf(entries));
    }
    /** Retained for older clients; new inspection provides full progress and
     * exact causes without truncating details into a single toast. */
    public synchronized String factionBatchStatus(int id){
        FactoryInspection status=inspectFactory(id);
        return status.state()+"_"+status.facility()+
            (status.recipe().equals("-")?"":"_"+status.recipe());
    }
    /** All base PvP damage passes through this gate, including future explosives. */
    public synchronized boolean damageDevice(int attackerId,int deviceIndex,int amount,long utcMillis){
        Player attacker=players.get(attackerId);
        if(attacker==null||attacker.dead||deviceIndex<0||deviceIndex>=world.devices.size()||
           amount<=0||amount>250)return false;
        World.Device device=world.devices.get(deviceIndex);
        if(device.hp<=0||attacker.accountKey.equals(device.ownerKey)||
           factions.allied(attacker.accountKey,device.ownerKey))return false;
        if(device.ownerKey!=null&&device.ownerKey.startsWith("acct_")&&
           raidProtection.protectedOffline(device.ownerKey,utcMillis))return false;
        device.hp=Math.max(0,device.hp-amount);
        if(device.hp==0&&(device.kind==STORAGE_CRATE||device.kind==CARGO_LAYDOWN))device.storage.destroy();
        if((device.kind==BEGOTTEN_BROOD_NEST||
            device.kind==BEGOTTEN_SPORE_BASIN||
            device.kind==BEGOTTEN_CHITIN_VAT||
            device.kind==BEGOTTEN_MEMBRANE_LAB||
            device.kind==NUTRIENT_DIGESTOR||
            device.kind==BEGOTTEN_ORGAN_LATTICE)&&device.productionActive)
            device.productionMs=Math.max(0,device.productionMs-amount*1000L);
        if((device.kind==PENITENT_VOTIVE_ALTAR||
            device.kind==PENITENT_RELIQUARY||
            device.kind==PENITENT_CANTOR_DAIS||
            device.kind==PENITENT_CHOIR_RELAY||
            device.kind==TERROR_COLLECTOR||
            device.kind==PENITENT_WARD_SANCTUM)&&device.productionActive)
            device.productionMs=0; // sacred rite must begin its chant again
        if(device.hp==0){
            if(device.kind==CONVEYOR_LINE){
                device.routeItem="";device.routeMs=0;device.routeReverse=false;
            }
            if(device.kind==STEAM_BOILER)device.steamMs=0;
            if(device.kind==GENERATOR)device.electricMs=0;
            device.productionActive=false;
            device.productionRecipeId="";
            device.queuedRecipeId="";
            device.productionMs=0;
        }
        return true;
    }
    /** Scores current threats for each selectable spawn without secretly denying chosen risk. */
    public record SpawnRisk(int index,int score,String label){}
    public synchronized List<SpawnRisk> spawnRisks(int id){
        Player player=player(id);
        String account=player==null?null:player.accountKey;
        List<SpawnRisk> ranks=new ArrayList<>();
        boolean needsWireCompression=false;
        for(int i=0;i<world.spawns.length;i++){
            double[] point=world.spawns[i];
            if(!free(point[0],point[1])){
                ranks.add(new SpawnRisk(i,BLOCKED_SPAWN_SCORE,"BLOCKED"));
                continue;
            }
            int risk=player==null?0:player.earlySpawnDeaths[i]*14;
            for(Player enemy:players.values()){
                if(enemy.id==id||enemy.dead||
                   factions.allied(account,enemy.accountKey))continue;
                double distance=Math.hypot(enemy.x-point[0],enemy.y-point[1]);
                if(distance<10)risk+=Math.max(0,(int)(65-distance*5));
                if(distance<15&&clear(enemy.x,enemy.y,point[0],point[1]))risk+=30;
            }
            for(World.Device device:world.devices){
                if(device.hp<=0||device.kind!=TURRET||device.ownerId==id||
                   factions.allied(account,device.ownerKey))continue;
                double distance=Math.hypot(device.x-point[0],device.y-point[1]);
                if(distance<7&&clear(device.x,device.y,point[0],point[1]))
                    risk+=Math.max(0,95-(int)(distance*8));
            }
            for(World.Npc npc:world.npcs){
                if(npc.hp<=0)continue;
                double distance=Math.hypot(npc.x-point[0],npc.y-point[1]);
                if(distance<4)risk+=Math.max(0,35-(int)(distance*7));
            }
            String label=risk>=55?"DANGER":risk>=20?"CAUTION":"SAFE";
            ranks.add(new SpawnRisk(i,risk,label));
            needsWireCompression|=risk>=BLOCKED_SPAWN_SCORE;
        }
        // Old and current clients reserve 1000 and above for physically blocked starts.
        if(!needsWireCompression)return List.copyOf(ranks);
        var scores=ranks.stream().filter(risk->!risk.label().equals("BLOCKED"))
            .map(SpawnRisk::score).distinct().sorted(Comparator.reverseOrder()).toList();
        Map<Integer,Integer> wireScores=new HashMap<>();
        int ceiling=BLOCKED_SPAWN_SCORE-1;
        for(int score:scores){
            int limited=Math.min(score,ceiling);
            wireScores.put(score,limited);
            ceiling=limited-1;
        }
        return ranks.stream().map(risk->risk.label().equals("BLOCKED")?risk:
            new SpawnRisk(risk.index(),wireScores.get(risk.score()),risk.label())).toList();
    }
    /** Remaining mandatory death lockout, measured only by the host simulation clock. */
    public synchronized long respawnRemainingMs(int id){
        Player p=player(id);
        if(p==null||!p.dead)return 0;
        return Math.max(0,RESPAWN_DELAY_MS-(clock-p.respawnAt));
    }
    public synchronized boolean respawn(int id,int spawn){
        Player p=player(id);
        if(p==null||!p.dead||spawn<0||spawn>=world.spawns.length||clock-p.respawnAt<RESPAWN_DELAY_MS)return false;
        if(!free(world.spawns[spawn][0],world.spawns[spawn][1]))return false;
        p.x=world.spawns[spawn][0];p.y=world.spawns[spawn][1];
        p.resetWalkingPose();
        p.lastSpawnIndex=spawn;p.lastSpawnAt=clock;
        p.spawnX=p.x;p.spawnY=p.y;
        p.protectedUntil=clock+5000+respawnRandom.nextInt(3001);
        p.ready=true;
        p.hp=100;p.sanity=75;p.dead=false;p.moveAt=clock;
        p.starvationMs=0;p.dehydrationMs=0;
        // No free weapons/ammo are magically returned after death.
        refreshVisibility(p);return true;
    }
    /** Seat changes are authoritative and never accept client coordinates. */
    public synchronized boolean enterVehicle(int id,int carIndex){
        Player p=players.get(id);
        if(p==null||p.dead||!p.onGround()||!vehicles.enter(id,p.x,p.y,carIndex))return false;
        Vehicles.State car=vehicles.state(carIndex);
        p.x=car.x();p.y=car.y();p.angle=car.heading();
        p.resetWalkingPose();
        p.moveAt=clock;breakGrace(p);return true;
    }
    public synchronized boolean exitVehicle(int id){
        Player p=players.get(id);
        if(p==null)return false;
        double[] at=vehicles.exit(id);
        if(at==null)return false;
        p.x=at[0];p.y=at[1];p.resetWalkingPose();p.moveAt=clock;refreshVisibility(p);
        return true;
    }
    public synchronized boolean driveVehicle(int id,double throttle,double steering){
        Player p=players.get(id);
        return p!=null&&!p.dead&&vehicles.input(id,throttle,steering);
    }
    /** Players must leave the cab and physically visit a fixed resource yard. */
    public synchronized boolean loadTruck(int playerId,int carId,int yardId){
        Player player=players.get(playerId);
        return player!=null&&!player.dead&&player.onGround()&&
            cargo.load(playerId,player.x,player.y,carId,yardId);
    }
    public synchronized boolean recoverTruckLoad(int playerId,int carId,int droppedId){
        Player player=players.get(playerId);
        return player!=null&&!player.dead&&player.onGround()&&
            cargo.recover(playerId,player.x,player.y,carId,droppedId);
    }
    public enum FreightBayDeliveryStatus { STORED, NO_CRATE, BLOCKED, FULL }
    public record CargoUnloadResult(boolean accepted,int laydownLoads,FreightBayDeliveryStatus freightBayStatus) {
        private CargoUnloadResult(boolean accepted,int laydownLoads){this(accepted,laydownLoads,null);}
        public boolean usedLaydown(){return laydownLoads>=0;}
    }

    public synchronized boolean unloadTruck(int playerId,int carId){
        return unloadTruckResult(playerId,carId).accepted();
    }

    /** An eligible permanent bay or laydown receives freight before ordinary camp staging. */
    public synchronized CargoUnloadResult unloadTruckResult(int playerId,int carId){
        Player p=players.get(playerId);
        if(p==null||p.dead||!p.onGround()||p.accountKey==null||
           !p.accountKey.matches("acct_[a-f0-9]{64}")||
           vehicles.carDrivenBy(playerId)>=0)return new CargoUnloadResult(false,-1);
        World.Device bay=world.devices.stream().filter(d->d.hp>0&&d.kind==FREIGHT_BAY&&
            p.accountKey.equals(d.ownerKey)&&cargo.canUnloadAtReceiver(playerId,p.x,p.y,carId,d.x,d.y))
            .min(Comparator.comparingDouble(d->Math.hypot(p.x-d.x,p.y-d.y))).orElse(null);
        if(bay!=null)return unloadAtFreightBay(p,carId,bay);
        World.Device laydown=world.devices.stream().filter(d->d.hp>0&&d.kind==CARGO_LAYDOWN&&
            p.accountKey.equals(d.ownerKey)&&cargo.canUnloadAtReceiver(playerId,p.x,p.y,carId,d.x,d.y))
            .min(Comparator.comparingDouble(d->Math.hypot(p.x-d.x,p.y-d.y))).orElse(null);
        if(laydown!=null){
            int loads=laydown.storage.units();
            if(loads>=CargoHaulage.LAYDOWN_CAPACITY)return new CargoUnloadResult(false,loads);
            if(!cargo.unloadToStorage(playerId,p.x,p.y,carId,laydown.x,laydown.y,laydown.storage))
                throw new IllegalStateException("Eligible laydown rejected verified freight");
            recordCargoDelivery(p);
            return new CargoUnloadResult(true,loads+1);
        }
        for(World.Device camp:world.devices){
            if(camp.hp<=0||camp.kind!=CAMP_STAKE||
               !p.accountKey.equals(camp.ownerKey))continue;
            // Unload to fixed camp storage before temporary carried staging.
            for(World.Device d:world.devices)
                if(d.hp>0&&d.kind==STORAGE_CRATE&&
                   p.accountKey.equals(d.ownerKey)&&
                   Math.hypot(d.x-camp.x,d.y-camp.y)<=CargoHaulage.MAX_STORAGE_DISTANCE&&
                   cargo.unloadToStorage(playerId,p.x,p.y,carId,
                       camp.x,camp.y,d.x,d.y,d.storage)){
                    recordCargoDelivery(p);
                    return new CargoUnloadResult(true,-1);
                }
            if(cargo.unload(playerId,p.x,p.y,carId,camp.x,camp.y,p.survival)){
                recordCargoDelivery(p);
                return new CargoUnloadResult(true,-1);
            }
        }
        return new CargoUnloadResult(false,-1);
    }
    private CargoUnloadResult unloadAtFreightBay(Player player,int carId,World.Device bay){
        Vehicles.State truck=vehicles.state(carId);
        if(truck==null||!clear(player.x,player.y,bay.x,bay.y)||
           !clear(player.x,player.y,truck.x(),truck.y())||!clear(truck.x(),truck.y(),bay.x,bay.y))
            return new CargoUnloadResult(false,-1,FreightBayDeliveryStatus.BLOCKED);
        var crates=world.devices.stream().filter(crate->crate.hp>0&&crate.kind==STORAGE_CRATE&&
            player.accountKey.equals(crate.ownerKey)&&!world.detailedCity(crate.x,crate.y)&&
            Math.hypot(crate.x-bay.x,crate.y-bay.y)<=CargoHaulage.MAX_STORAGE_DISTANCE)
            .sorted(Comparator.comparingDouble(crate->Math.hypot(crate.x-bay.x,crate.y-bay.y))).toList();
        if(crates.isEmpty())return new CargoUnloadResult(false,-1,FreightBayDeliveryStatus.NO_CRATE);
        boolean crateReachable=false;
        for(World.Device crate:crates){
            if(!clear(bay.x,bay.y,crate.x,crate.y))continue;
            crateReachable=true;
            if(cargo.unloadToStorage(player.id,player.x,player.y,carId,bay.x,bay.y,crate.storage)){
                recordCargoDelivery(player);
                return new CargoUnloadResult(true,-1,FreightBayDeliveryStatus.STORED);
            }
        }
        return new CargoUnloadResult(false,-1,crateReachable?FreightBayDeliveryStatus.FULL:FreightBayDeliveryStatus.BLOCKED);
    }
    private void recordCargoDelivery(Player player){
        breakGrace(player);
        player.progression.reward(CharacterProgression.Skill.SCAVENGING,18,clock,3000);
    }

    public enum LaydownWithdrawalStatus { TAKEN, NO_REACHABLE_LAYDOWN, EMPTY, PACK_FULL, INVALID_ITEM }
    public record LaydownWithdrawal(LaydownWithdrawalStatus status,int loads){}

    /** Only the live owner on foot can move one genuine stored load to carried stock. */
    public synchronized LaydownWithdrawal withdrawLaydownFreight(int id,SurvivalCrafting.Item item){
        if(!CargoHaulage.laydownFreight(item))
            return new LaydownWithdrawal(LaydownWithdrawalStatus.INVALID_ITEM,-1);
        Player player=players.get(id);
        if(player==null||player.dead||!player.onGround()||player.accountKey==null||
           !player.accountKey.matches("acct_[a-f0-9]{64}")||vehicles.carDrivenBy(id)>=0)
            return new LaydownWithdrawal(LaydownWithdrawalStatus.NO_REACHABLE_LAYDOWN,-1);
        for(World.Device device:world.devices){
            if(device.hp<=0||device.kind!=CARGO_LAYDOWN||!player.accountKey.equals(device.ownerKey)||
               world.detailedCity(device.x,device.y)||Math.hypot(player.x-device.x,player.y-device.y)>2.6||
               !world.lineClear(player.x,player.y,device.x,device.y))continue;
            if(device.storage.count(item)==0)return new LaydownWithdrawal(LaydownWithdrawalStatus.EMPTY,-1);
            if(!player.survival.canAcquire(item,1,true))
                return new LaydownWithdrawal(LaydownWithdrawalStatus.PACK_FULL,-1);
            if(!device.storage.withdraw(player.survival,item,1))
                throw new IllegalStateException("Verified laydown withdrawal changed before transfer");
            breakGrace(player);
            return new LaydownWithdrawal(LaydownWithdrawalStatus.TAKEN,device.storage.units());
        }
        return new LaydownWithdrawal(LaydownWithdrawalStatus.NO_REACHABLE_LAYDOWN,-1);
    }
    /** Damage originates at host-verified attack events, never client HP reports. */
    public synchronized boolean damageTruck(int attackerId,int carId,int amount){
        Player attacker=players.get(attackerId);
        Vehicles.State car=vehicles.state(carId);
        if(attacker==null||attacker.dead||!attacker.onGround()||car==null||amount<1||amount>100||
           vehicles.carDrivenBy(attackerId)>=0||
           Math.hypot(attacker.x-car.x(),attacker.y-car.y())>8||
           !world.lineClear(attacker.x,attacker.y,car.x(),car.y()))return false;
        boolean hit=vehicles.damageCar(carId,amount);
        if(hit)cargo.advance(0);
        return hit;
    }
    /** A FIRE recipe requires an adjacent, living and allied physical workstation. */
    public synchronized boolean craftStation(int id,String recipe){
        Player p=players.get(id);
        if(p==null||p.dead||!p.onGround()||recipe==null||clock<p.craftReadyAt||
           vehicles.carDrivenBy(id)>=0)return false;
        SurvivalCrafting.Recipe record=SurvivalCrafting.recipes().get(recipe);
        if(record==null||record.station()!=SurvivalCrafting.Station.FIRE)return false;
        boolean nearFire=false;
        for(World.Device d:world.devices){
            if(d.hp<=0||d.kind!=FIELD_FIRE||
               !(p.accountKey.equals(d.ownerKey)||factions.allied(p.accountKey,d.ownerKey)))
                continue;
            if(Math.hypot(p.x-d.x,p.y-d.y)<=2.2&&clear(p.x,p.y,d.x,d.y)){
                nearFire=true;break;
            }
        }
        if(!nearFire||!p.survival.craft(recipe,SurvivalCrafting.Station.FIRE))return false;
        p.craftReadyAt=clock+Math.round(4000*p.progression.craftingMultiplier());
        breakGrace(p);
        p.progression.reward(CharacterProgression.Skill.ENGINEERING,9,clock,3500);
        return true;
    }
    /** Actual owned/allied workbench with unobstructed reach, inventory
     * debit, cooldown and XP, identical transaction discipline as fire. */
    public synchronized boolean craftWorkbench(int id,String recipe){
        Player p=players.get(id);
        if(p==null||p.dead||recipe==null||clock<p.craftReadyAt||
            vehicles.carDrivenBy(id)>=0)return false;
        SurvivalCrafting.Recipe record=SurvivalCrafting.recipes().get(recipe);
        if(record==null||record.station()!=SurvivalCrafting.Station.WORKBENCH)return false;
        boolean reachable=false;
        for(World.Device d:world.devices){
            if(d.hp<=0||d.kind!=FIELD_BENCH||
               !(p.accountKey.equals(d.ownerKey)||factions.allied(p.accountKey,d.ownerKey)))
                continue;
            if(Math.hypot(p.x-d.x,p.y-d.y)<=2.2&&
                world.lineClear(p.x,p.y,d.x,d.y)){
                reachable=true;break;
            }
        }
        if(!reachable||!p.survival.craft(recipe,SurvivalCrafting.Station.WORKBENCH))
            return false;
        p.craftReadyAt=clock+Math.round(4000*p.progression.craftingMultiplier());
        breakGrace(p);
        p.progression.reward(CharacterProgression.Skill.ENGINEERING,12,clock,3500);
        return true;
    }
    /** Food and clean water are physically carried items, consumed only by
     * the authoritative actor. Using supplies cancels nonoffensive spawn grace. */
    public synchronized boolean consumeSurvival(int id,SurvivalCrafting.Item item){
        Player p=players.get(id);
        if(p==null||p.dead||item==null||!p.survival.consume(item))return false;
        breakGrace(p);
        return true;
    }
    /** HAND recipes only: server verifies item costs, cooldown and authenticated player inventory. */
    public synchronized boolean craftHand(int id,String recipe){
        Player p=players.get(id);
        if(p==null||p.dead||!p.onGround()||recipe==null||clock<p.craftReadyAt||
           vehicles.carDrivenBy(id)>=0)return false;
        SurvivalCrafting.Recipe record=SurvivalCrafting.recipes().get(recipe);
        if(record==null||record.station()!=SurvivalCrafting.Station.HAND||
           !p.survival.craft(recipe,SurvivalCrafting.Station.HAND))return false;
        p.craftReadyAt=clock+Math.round(4000*p.progression.craftingMultiplier());
        breakGrace(p);
        p.progression.reward(CharacterProgression.Skill.ENGINEERING,9,clock,3500);
        return true;
    }
    /** Drives health regeneration, devices and host-owned hostile AI. */
    public synchronized void advance(long ms){
        if(ms<=0||ms>1000)throw new IllegalArgumentException("bounded fixed tick required");
        clock+=ms;
        listeningCasts.values().removeIf(cast -> clock - cast.startedAt >= ListeningHorror.COOLDOWN_MS);
        lastUtilityTickMs=ms;
        thrown.advance(ms);
        arsenal.advance(ms);
        vehicles.advance(ms);
        cargo.advance(ms);
        // Server-owned Lost spawning: fixed ruin ownership, local caps,
        // lifetime/death tracking and no appearance within player sight.
        List<double[]> observers=new ArrayList<>();
        for(Player p:players.values())if(!p.dead)observers.add(new double[]{p.x,p.y});
        world.lostSites.advance(clock,observers);
        for(Player p:players.values()){
            int carId=vehicles.carDrivenBy(p.id);
            if(carId>=0){
                Vehicles.State car=vehicles.state(carId);
                p.x=car.x();p.y=car.y();p.angle=car.heading();p.moveAt=clock;
                if(p.dead||car.hp()<=0)vehicles.disconnect(p.id);
            }
            if(p.dead)continue;
            p.progression.aliveTick(ms);
            // Genuine alive-time survival XP, not client-claimed AFK "challenges".
            if(p.progression.view().aliveMs()%300_000L<ms)
                p.progression.reward(CharacterProgression.Skill.SURVIVAL,
                    20,clock,300_000);
            p.survival.advance(ms);
            SurvivalCrafting.Status vitals=p.survival.status();
            boolean starving=vitals.hunger()==0;
            boolean dehydrated=vitals.hydration()==0;
            // Each unmet need has its own five-second host clock. A player
            // cannot inherit the world clock's phase or the other need's
            // exposure when food and water run out at different times.
            int deprivationDamage=0;
            if(starving){
                p.starvationMs+=ms;
                if(p.starvationMs>=5000){p.starvationMs-=5000;deprivationDamage+=2;}
            }else p.starvationMs=0;
            if(dehydrated){
                p.dehydrationMs+=ms;
                if(p.dehydrationMs>=5000){p.dehydrationMs-=5000;deprivationDamage+=3;}
            }else p.dehydrationMs=0;
            // Tactical shields cannot absorb biological injury; grace still applies.
            if(deprivationDamage>0)applyDeprivationDamage(p,deprivationDamage);
            // Never passively heal the damage away while either need is empty.
            // Food/water consumption resumes normal recovery after combat rest.
            if(!p.dead&&!starving&&!dehydrated&&clock-p.lastHurt>=5000&&
               clock%1000<ms)
                p.hp=Math.min(100,p.hp+2);
            refreshVisibility(p);
        }
        advanceFactoryUtilities(ms);
        for(World.Device d:world.devices){
            if(d.hp<=0)continue;
            d.cooldown=Math.max(0,d.cooldown-ms/1000.0);
            if(d.kind==HEALTH_STATION&&clock%500<ms)for(Player p:players.values()){
                if(!p.dead&&p.onGround()&&Math.hypot(p.x-d.x,p.y-d.y)<2){
                    p.hp=Math.min(100,p.hp+3);p.sanity=Math.min(100,p.sanity+2);
                }
            }
            if(d.kind==REVIVE_STATION)for(Player p:players.values()){
                if(p.dead&&p.onGround()&&clock-p.respawnAt>=STATION_REVIVE_DELAY_MS&&Math.hypot(p.x-d.x,p.y-d.y)<2){
                    p.hp=35;p.sanity=40;p.dead=false;p.moveAt=clock;refreshVisibility(p);
                }
            }
            if(d.kind==TURRET&&d.cooldown<=0){
                Player opponent=null;double nearest=6;
                for(Player p:players.values()){
                    if(p.dead||!p.onGround()||p.id==d.ownerId||p.accountKey.equals(d.ownerKey)||
                       factions.allied(p.accountKey,d.ownerKey)||
                        Math.hypot(p.x-d.x,p.y-d.y)>=nearest||!clear(d.x,d.y,p.x,p.y))continue;
                    // Prototype turret is a public hazard; future build owner/team should be recorded.
                    opponent=p;nearest=Math.hypot(p.x-d.x,p.y-d.y);
                }
                World.Npc npc=null;
                if(factions.faction(d.ownerKey)!=CharacterRoster.Faction.THE_BEGOTTEN)
                    for(World.Npc n:world.npcs){
                        double range=Math.hypot(n.x-d.x,n.y-d.y);
                        if(n.hp>0&&range<nearest&&clear(d.x,d.y,n.x,n.y)){
                            npc=n;nearest=range;opponent=null;
                        }
                    }
                if(npc!=null){npc.hp-=18;d.cooldown=.45;}
                else if(opponent!=null){damage(opponent,12,2);d.cooldown=.45;}
            }
        }
        for(World.Npc n:world.npcs){
            if(n.hp<=0)continue;
            n.cooldown=Math.max(0,n.cooldown-ms/1000.0);
            Player nearest=null;double best=10;
            for(Player p:players.values()){
                double dist=Math.hypot(p.x-n.x,p.y-n.y);
                if(!p.dead&&p.onGround()&&factions.faction(p.accountKey)!=CharacterRoster.Faction.THE_BEGOTTEN&&
                   p.visibility>.10&&dist<best&&clear(n.x,n.y,p.x,p.y)){
                    nearest=p;best=dist;
                }
            }
            // Loaded, moving trucks are audible beyond visual aggro range.
            // The host owns vehicle state, so clients cannot suppress noise.
            // Hearing does not require line of sight; a hostile follows the
            // truck's current position and still obeys world collision.
            for(Vehicles.State truck:vehicles.states()){
                if(truck.driverId()<0||Math.abs(truck.speed())<.35||
                   vehicles.cargo(truck.id()).resourceType()==null)continue;
                Player driver=players.get(truck.driverId());
                if(driver==null||driver.dead||
                   factions.faction(driver.accountKey)==CharacterRoster.Faction.THE_BEGOTTEN)
                    continue;
                double distance=Math.hypot(truck.x()-n.x,truck.y()-n.y);
                if(distance<=26&&(nearest==null||distance<best)){
                    nearest=driver;best=distance;
                }
            }
            // Drifters alone use the committed bone-shiv telegraph.
            // Other Lost families retain the existing basic melee until
            // their own authored weapons are actually integrated.
            if(LostBoneShiv.advance(this,n,nearest,ms))continue;
            if(nearest==null)continue;
            if(best>.85){
                double nx=n.x+(nearest.x-n.x)/best*.55*arsenal.speed(n)*ms/1000;
                double ny=n.y+(nearest.y-n.y)/best*.55*arsenal.speed(n)*ms/1000;
                if(free(nx,n.y))n.x=nx;if(free(n.x,ny))n.y=ny;
            } else if(!"lost-drifter".equals(n.kind)&&n.cooldown<=0){
                damage(nearest,8,8);n.cooldown=1.2;
            }
        }
    }
}
