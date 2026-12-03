package veil;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.*;

/** Offline updater checks: payload, traversal, recovery, saves and idempotency. */
public final class DesktopUpdaterTest {
    private static void yes(boolean value,String message){
        if(!value)throw new AssertionError(message);
    }
    private static byte[] zip(Map<String,String> entries)throws IOException{
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(ZipOutputStream output=new ZipOutputStream(bytes)){
            for(var entry:entries.entrySet()){
                output.putNextEntry(new ZipEntry(entry.getKey()));
                output.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
    private static void delete(Path dir)throws IOException {
        if(!Files.exists(dir))return;
        try(var walk=Files.walk(dir)){
            for(Path p:walk.sorted(Comparator.reverseOrder()).toList())
                Files.deleteIfExists(p);
        }
    }
    private static void verifyExclusiveLauncher(Path root)throws Exception{
        Path stage=Files.createDirectory(root.resolve(".update-stage"));
        Path inProgress=stage.resolve("MaleficVeil.jar");
        Files.writeString(inProgress,"another updater is preparing this payload");
        String executable=System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")?"java.exe":"java";
        Path java=Path.of(System.getProperty("java.home"),"bin",executable);
        try(var channel=FileChannel.open(root.resolve(".update-lock"),
                StandardOpenOption.CREATE,StandardOpenOption.WRITE);var lock=channel.lock()){
            var second=new ProcessBuilder(java.toString(),"-Djava.awt.headless=true","-cp",
                System.getProperty("java.class.path"),"veil.DesktopUpdater",root.toString(),"--check")
                .redirectErrorStream(true).redirectOutput(root.resolve("second-launcher.log").toFile()).start();
            if(!second.waitFor(20,TimeUnit.SECONDS)){
                second.destroyForcibly();second.waitFor(5,TimeUnit.SECONDS);
                throw new AssertionError("Concurrent launcher did not finish promptly");
            }
            yes(second.exitValue()==2&&Files.readString(root.resolve("logs/updater.log")).contains("UPDATE_BUSY"),
                "Concurrent launcher did not report that the updater was busy");
            yes(Files.readString(inProgress).equals("another updater is preparing this payload"),
                "Concurrent launcher disturbed the active update stage");
        }
        DesktopUpdater.recover(root);
        yes(!Files.exists(stage),"Abandoned staging directory remained after the lock was released");
    }
    private static void verifyStableUpdate(Path root,String previous,String next)throws Exception{
        Path marker=root.resolve("version.txt"),trust=root.resolve("stable-release.pub");
        String current="stable=1.0.0\ncommit="+previous;
        String target="stable=1.0.1\ncommit="+next;
        Files.writeString(marker,current);
        DesktopUpdater.Download noNetwork=(url,cap)->{throw new AssertionError("Stable preflight contacted "+url);};
        try{
            DesktopUpdater.update(root,"--check",false,noNetwork);
            throw new AssertionError("Stable marker without trust anchor accepted");
        }catch(IOException rejected){yes(rejected.getMessage().contains("trust anchor"),rejected.getMessage());}
        var key=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Files.write(trust,key.getPublic().getEncoded());
        Files.writeString(marker,previous);
        try{
            DesktopUpdater.update(root,"--check",false,noNetwork);
            throw new AssertionError("Incomplete stable setup fell back to the development feed");
        }catch(IOException rejected){yes(rejected.getMessage().contains("stable install version"),rejected.getMessage());}
        Files.writeString(marker,current);
        String archive="MaleficVeil-1.0.1.zip";
        byte[] payload=zip(Map.of("MaleficVeil.jar","stable game","version.txt",target,
            "updater.jar","stable updater","assets/game/version.txt","stable assets",
            "lib/shared-psx-weather-java17-v1.jar","stable weather"));
        byte[] manifest=("channel=stable\nversion=1.0.1\ntag=v1.0.1\ncommit="+next+
            "\narchive="+archive+"\nsha256="+DesktopUpdater.sha256(payload)+"\n").getBytes(StandardCharsets.US_ASCII);
        var signer=Signature.getInstance("Ed25519");
        signer.initSign(key.getPrivate());
        signer.update(manifest);
        byte[] signature=signer.sign();
        String base="https://github.com/mrcalzon02/The-Malefic-Veil/releases/download/v1.0.1/";
        byte[] catalog=("""
            [{"tag_name":"v1.0.1","published_at":"2026-12-03T00:00:00Z","draft":false,"prerelease":false,"assets":[
              {"name":"update.properties","browser_download_url":"%supdate.properties"},
              {"name":"update.properties.sig","browser_download_url":"%supdate.properties.sig"},
              {"name":"%s","browser_download_url":"%s%s"}]}]
            """).formatted(base,base,archive,base,archive).getBytes(StandardCharsets.UTF_8);
        Map<String,byte[]> assets=Map.of(base+"update.properties",manifest,base+"update.properties.sig",signature,
            base+archive,payload,"https://api.github.com/repos/mrcalzon02/The-Malefic-Veil/releases?per_page=100&page=1",catalog);
        DesktopUpdater.Download feed=(url,cap)->Objects.requireNonNull(assets.get(url.toString()));
        manifest[0]^=1;
        try{
            DesktopUpdater.update(root,"--install",false,feed);
            throw new AssertionError("Invalid stable update signature accepted");
        }catch(IOException rejected){yes(rejected.getMessage().contains("signature mismatch"),rejected.getMessage());}
        yes(DesktopUpdater.installed(root).equals(current),"Failed signature changed the installed version");
        manifest[0]^=1;
        DesktopUpdater.update(root,"--install",false,feed);
        yes(DesktopUpdater.installed(root).equals(target),"Signed stable update did not install");
        yes(Files.readString(root.resolve("MaleficVeil.jar")).equals("stable game"),"Signed game payload was lost");
        yes(Arrays.equals(Files.readAllBytes(trust),key.getPublic().getEncoded()),"Stable trust anchor was replaced");
        yes(Files.readString(root.resolve("worlds/settlement/save.dat")).equals("my pre-1.0 save"),
            "Stable update changed the save");
        DesktopUpdater.update(root,"--install",false,(url,cap)->{
            yes(url.getHost().equals("api.github.com"),"Installed stable version downloaded an equal release");
            return catalog;
        });
    }
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory("malefic-updater-test-");
        String previous="a".repeat(40),next="b".repeat(40);
        try{
            byte[] contents="verified build".getBytes(StandardCharsets.UTF_8);
            yes(DesktopUpdater.sha256(contents).length()==64,"SHA256 formatting");
            DesktopUpdater.installZip(zip(Map.of("MaleficVeil.jar","verified build")),root);
            yes(Arrays.equals(contents,Files.readAllBytes(root.resolve("MaleficVeil.jar"))),
                "Extracted file corrupted");
            boolean rejected=false;
            try{DesktopUpdater.installZip(zip(Map.of("../evil.dat","escape")),root);}
            catch(IOException expected){rejected=true;}
            yes(rejected,"Path traversal accepted");
            yes(!Files.exists(root.resolve("../evil.dat").normalize()),
                "Traversal escaped installation root");
            rejected=false;
            try{DesktopUpdater.installZip(zip(Map.of("saved-world/world.properties","bad")),root);}
            catch(IOException expected){rejected=true;}
            yes(rejected,"Updater attempted to write save data");
            Files.createDirectories(root.resolve("worlds/settlement"));
            Files.writeString(root.resolve("worlds/settlement/save.dat"),"my pre-1.0 save");
            Files.writeString(root.resolve("MaleficVeil.jar"),"old game");
            Files.writeString(root.resolve("version.txt"),previous);
            Files.writeString(root.resolve("updater.jar"),"old updater");
            Files.createDirectories(root.resolve("assets/game"));
            Files.writeString(root.resolve("assets/game/old.txt"),"old art");
            Files.createDirectories(root.resolve("lib"));
            Files.writeString(root.resolve("lib/shared-psx-weather-java17-v1.jar"),"old weather");
            byte[] release=zip(Map.of(
                "MaleficVeil.jar","new game",
                "version.txt",next,
                "updater.jar","new updater",
                "assets/game/new.txt","new art",
                "lib/shared-psx-weather-java17-v1.jar","new weather"));
            DesktopUpdater.applyVerified(root,release,next);
            yes(DesktopUpdater.installed(root).equals(next),"Upgrade version missing");
            yes(Files.readString(root.resolve("MaleficVeil.jar")).equals("new game"),
                "Upgrade game missing");
            yes(Files.readString(root.resolve("updater.jar")).equals("new updater"),
                "Upgrade bootstrap missing");
            yes(Files.readString(root.resolve("lib/shared-psx-weather-java17-v1.jar"))
                .equals("new weather"),"Shared weather dependency missing");
            yes(!Files.exists(root.resolve("assets/game/old.txt")),"Obsolete assets not retired");
            yes(Files.readString(root.resolve("worlds/settlement/save.dat"))
                .equals("my pre-1.0 save"),"Save data modified by upgrade");
            // Fail validation before changing the live files.
            rejected=false;
            try{DesktopUpdater.applyVerified(root,
                zip(Map.of("MaleficVeil.jar","incomplete")),previous);}
            catch(IOException expected){rejected=true;}
            yes(rejected,"Incomplete upgrade accepted");
            yes(DesktopUpdater.installed(root).equals(next),
                "Invalid archive damaged live version");
            // Model termination after backup and partial replacement.
            Path backup=root.resolve(".update-backup");
            Files.createDirectories(backup);
            Files.move(root.resolve("MaleficVeil.jar"),backup.resolve("MaleficVeil.jar"));
            Files.move(root.resolve("version.txt"),backup.resolve("version.txt"));
            Files.writeString(root.resolve(".update-state"),"BACKUP");
            DesktopUpdater.recover(root);
            yes(DesktopUpdater.installed(root).equals(next),
                "Interrupted backup did not recover");
            Files.createDirectories(backup);
            for(String name:List.of("MaleficVeil.jar","version.txt",
                "updater.jar","assets/game","lib/shared-psx-weather-java17-v1.jar")){
                Path source=root.resolve(name),destination=backup.resolve(name);
                Files.createDirectories(destination.getParent());
                Files.move(source,destination);
            }
            Files.writeString(root.resolve("MaleficVeil.jar"),"partial update");
            Files.writeString(root.resolve("version.txt"),"bad revision");
            Files.writeString(root.resolve(".update-state"),"INSTALL");
            DesktopUpdater.recover(root);
            yes(DesktopUpdater.installed(root).equals(next),
                "Interrupted install did not restore old version");
            yes(Files.readString(root.resolve("MaleficVeil.jar")).equals("new game"),
                "Interrupted install retained corrupt payload");
            yes(Files.readString(root.resolve("worlds/settlement/save.dat"))
                .equals("my pre-1.0 save"),"Recovery damaged saved world");
            yes(!Files.exists(root.resolve(".update-state")),"Journal not cleared");
            verifyExclusiveLauncher(root);
            verifyStableUpdate(root,previous,next);
            System.out.println("PASS DesktopUpdaterTest");
        }finally{delete(root);}
    }
}
