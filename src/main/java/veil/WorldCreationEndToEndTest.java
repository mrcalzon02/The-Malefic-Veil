package veil;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Actual creation -> durable host -> LAN join -> save -> restart -> reconnect. */
public final class WorldCreationEndToEndTest {
    private static void check(boolean ok,String description){
        if(!ok)throw new AssertionError(description);
    }
    public static void main(String[] args)throws Exception{
        String name="E2E_"+UUID.randomUUID().toString().replace("-","").substring(0,12);
        var settings=new WorldCreationConfig(name,42L,false,
            "solo","normal","normal",1,0);
        Path directory=settings.directory();
        try {
            settings.saveNew();
            check(WorldCreationConfig.load(directory).equals(settings),
                "World settings did not survive disk reload");
            check(WorldCreationConfig.list().contains(settings),
                "Saved world missing from world selector");
            // Exercise an actual legacy properties file before creating any world state.
            Path metadata=directory.resolve("world.properties");
            byte[] originalMetadata=Files.readAllBytes(metadata);
            Path worldIdPath=directory.resolve("world.id");
            byte[] originalWorldId=Files.readAllBytes(worldIdPath);
            Files.delete(worldIdPath);
            Properties legacyProperties=new Properties();
            legacyProperties.load(new ByteArrayInputStream(originalMetadata));
            legacyProperties.remove("cityLayout");
            try(OutputStream out=Files.newOutputStream(metadata)){legacyProperties.store(out,null);}
            var legacy=WorldCreationConfig.load(directory);
            check(legacy.cityLayout()==CityLayout.Version.LEGACY,
                "Legacy metadata changed a previously saved city layout");
            check(legacy.worldId().equals(WorldCreationConfig.load(directory).worldId()),
                "Legacy world ID changed on reload");
            check(!legacy.worldId().equals(settings.worldId()),
                "Pre-ID configuration unexpectedly used a newly allocated world ID");
            Files.write(metadata,originalMetadata);
            Files.write(worldIdPath,originalWorldId);
            var bots=HostAiSettings.defaults();
            try(LanServer server=new LanServer(0,settings.seed(),directory,
                    settings.hardcore(),bots)){
                check(server.match.world.seed==settings.seed(),"Host used wrong seed");
                check(server.match.world.city.version()==CityLayout.Version.FRONTAGE,
                    "New named world did not use the frontage layout");
                try(NetLink player=new NetLink("127.0.0.1",server.port())){
                    check(player.seed==settings.seed(),"Connected client seed mismatch");
                    check(player.cityVersion==settings.cityLayout(),"Connected client lost the layout version");
                    CityLayout clientMap=CityLayout.generate(player.seed,player.cityVersion);
                    check(clientMap.plots().equals(server.match.world.city.plots()),
                        "Host and client generated different city parcels");
                    check(clientMap.roadTiles().equals(server.match.world.city.roadTiles()),
                        "Host and client generated different access lanes");
                    player.sceneReady();
                    player.selectFaction(CharacterRoster.Faction.THE_UNRAVELED);
                }
                server.saveNow();
            }
            check(Files.exists(directory.resolve("host-rules.dat")),
                "Host hardcore rules not persisted");
            try(LanServer restarted=new LanServer(0,settings.seed(),directory,
                    settings.hardcore(),bots);
                NetLink player=new NetLink("127.0.0.1",restarted.port())){
                check(player.seed==settings.seed(),"Restarted world changed seed");
                check(player.cityVersion==settings.cityLayout(),"Restarted world changed parcel layout");
            }
            boolean rejected=false;
            try(LanServer invalid=new LanServer(0,settings.seed()+1,directory,
                    settings.hardcore(),bots)){}
            catch(IOException expected){rejected=true;}
            check(rejected,"Host accepted a changed saved seed");
            rejected=false;
            try(LanServer invalid=new LanServer(0,settings.seed(),directory,
                    true,bots)){}
            catch(IOException expected){rejected=true;}
            check(rejected,"Host accepted a changed hardcore rule");
            System.out.println("PASS WorldCreationEndToEndTest create-save-restart-join");
        }finally{
            if(Files.exists(directory)){
                try(var files=Files.walk(directory)){
                    for(Path path:files.sorted(Comparator.reverseOrder()).toList())
                        Files.deleteIfExists(path);
                }
            }
        }
    }
}
