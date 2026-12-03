package veil;

import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Immutable world creation rules. Saved before host boot and checked on every load. */
public record WorldCreationConfig(String worldName,long seed,boolean hardcore,
                                  String hostType,String enemyDensity,String loot,
                                  int maxPlayers,int aiPopulation,CityLayout.Version cityLayout,
                                  UUID worldId) {
    public WorldCreationConfig(String worldName,long seed,boolean hardcore,String hostType,
                               String enemyDensity,String loot,int maxPlayers,int aiPopulation,
                               CityLayout.Version cityLayout) {
        this(worldName,seed,hardcore,hostType,enemyDensity,loot,maxPlayers,aiPopulation,
            cityLayout,UUID.randomUUID());
    }
    public WorldCreationConfig(String worldName,long seed,boolean hardcore,String hostType,
                               String enemyDensity,String loot,int maxPlayers,int aiPopulation) {
        this(worldName,seed,hardcore,hostType,enemyDensity,loot,maxPlayers,aiPopulation,
            CityLayout.Version.FRONTAGE);
    }
    public WorldCreationConfig {
        if(worldId==null||cityLayout==null||worldName==null||!worldName.matches("[A-Za-z0-9][A-Za-z0-9 _-]{0,47}")||
            !Set.of("solo","multi").contains(hostType)||
            !Set.of("low","normal","high").contains(enemyDensity)||
            !Set.of("scarce","normal","abundant").contains(loot)||
            maxPlayers<1||maxPlayers>32||aiPopulation<0||aiPopulation>24||
            (hostType.equals("solo")&&maxPlayers!=1))
            throw new IllegalArgumentException("Invalid world creation settings");
    }
    public static WorldCreationConfig defaults(){
        return new WorldCreationConfig("New Settlement",new java.security.SecureRandom().nextLong(),
            false,"solo","normal","normal",1,6);
    }
    public static Path root(){return Path.of("worlds").toAbsolutePath().normalize();}
    public String folder(){return worldName.trim().replace(' ','_');}
    public Path directory(){return root().resolve(folder());}
    private Properties properties(){
        Properties p=new Properties();
        p.setProperty("name",worldName);
        p.setProperty("seed",Long.toString(seed));
        p.setProperty("hardcore",Boolean.toString(hardcore));
        p.setProperty("hostType",hostType);
        p.setProperty("enemyDensity",enemyDensity);
        p.setProperty("loot",loot);
        p.setProperty("maxPlayers",Integer.toString(maxPlayers));
        p.setProperty("aiPopulation",Integer.toString(aiPopulation));
        p.setProperty("cityLayout",Integer.toString(cityLayout.id()));
        return p;
    }
    public static WorldCreationConfig load(Path directory)throws IOException {
        Properties p=new Properties();
        try(InputStream in=Files.newInputStream(directory.resolve("world.properties"))){p.load(in);}
        try{
            if(p.size()!=(p.containsKey("cityLayout")?9:8))
                throw new IllegalArgumentException("Unexpected world fields");
            String h=p.getProperty("hardcore","");
            if(!h.equals("true")&&!h.equals("false"))
                throw new IllegalArgumentException("Invalid hardcore setting");
            String name=p.getProperty("name");
            long seed=Long.parseLong(p.getProperty("seed"));
            CityLayout.Version layout=CityLayout.Version.fromId(Integer.parseInt(p.getProperty("cityLayout","1")));
            UUID worldId=readWorldId(directory,name,seed,layout);
            WorldCreationConfig result=new WorldCreationConfig(name,seed,Boolean.parseBoolean(h),
                p.getProperty("hostType"),p.getProperty("enemyDensity"),p.getProperty("loot"),
                Integer.parseInt(p.getProperty("maxPlayers")),Integer.parseInt(p.getProperty("aiPopulation")),
                layout,worldId);
            if(!directory.toAbsolutePath().normalize().equals(result.directory()))
                throw new IllegalArgumentException("World directory/name mismatch");
            return result;
        }catch(RuntimeException invalid){throw new IOException("Corrupt world settings",invalid);}
    }
    private static final String WORLD_ID_FILE="world.id";
    private static UUID readWorldId(Path directory,String name,long seed,CityLayout.Version layout)throws IOException{
        Path file=directory.resolve(WORLD_ID_FILE);
        if(!Files.exists(file,LinkOption.NOFOLLOW_LINKS))return legacyWorldId(name,seed,layout);
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.size(file)!=37)
            throw new IOException("Invalid world identity file");
        String saved=Files.readString(file,StandardCharsets.US_ASCII);
        UUID id=UUID.fromString(saved.substring(0,36));
        if(!saved.equals(id+"\n"))throw new IOException("Invalid world identity file");
        return id;
    }
    private static UUID legacyWorldId(String name,long seed,CityLayout.Version layout){
        // Old configurations are read in place. Derive their ID from the
        // same immutable folder, seed and layout rather than rewriting them.
        String folder=name.trim().replace(' ','_');
        String identity="malefic-legacy-world:"+folder+":"+seed+":"+layout.id();
        return UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
    }
    public void saveNew()throws IOException{
        Path dir=directory();
        Files.createDirectories(root());
        if(Files.exists(dir))throw new FileAlreadyExistsException("World already exists: "+worldName);
        Files.createDirectory(dir);
        try{
            // The original settings schema remains readable by old game
            // releases. Publish the separate ID before world.properties.
            Path pendingId=Files.createTempFile(dir,".world-id-",".tmp");
            try{
                Files.writeString(pendingId,worldId+"\n",StandardCharsets.US_ASCII);
                Files.move(pendingId,dir.resolve(WORLD_ID_FILE),StandardCopyOption.ATOMIC_MOVE);
            }finally{Files.deleteIfExists(pendingId);}
            Path temp=Files.createTempFile(dir,".world-", ".tmp");
            try{
                try(OutputStream out=Files.newOutputStream(temp)){
                    properties().store(out,"The Malefic Veil world rules v1");
                }
                Files.move(temp,dir.resolve("world.properties"),StandardCopyOption.ATOMIC_MOVE);
            }finally{Files.deleteIfExists(temp);}
            if(!equals(load(dir)))throw new IOException("World configuration read-back mismatch");
        }catch(IOException failure){
            Files.deleteIfExists(dir.resolve("world.properties"));
            Files.deleteIfExists(dir.resolve(WORLD_ID_FILE));
            Files.deleteIfExists(dir);
            throw failure;
        }
    }
    public static List<WorldCreationConfig> list()throws IOException{
        if(!Files.isDirectory(root()))return List.of();
        List<WorldCreationConfig> worlds=new ArrayList<>();
        try(var stream=Files.list(root())){
            for(Path path:stream.filter(Files::isDirectory).sorted().toList()){
                if(Files.exists(path.resolve("world.properties")))worlds.add(load(path));
            }
        }
        return List.copyOf(worlds);
    }
}
