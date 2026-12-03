package veil;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Exercise the packaged updater against a byte-verified previous desktop and target OTA archive. */
public final class PackagedUpdateRecoveryTest {
    private static final List<String> MANAGED = List.of("MaleficVeil.jar", "updater.jar",
        "version.txt", "assets/game", "lib/shared-psx-weather-java17-v1.jar");
    private static final String JOURNAL = ".update-state";
    private static final String BACKUP = ".update-backup";
    private static final String STAGE = ".update-stage";

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }

    private static String digest(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[65536];
            for (int size; (size = input.read(buffer)) != -1;) digest.update(buffer, 0, size);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void unpackPortable(Path archive, Path root) throws IOException {
        try (var zip = new ZipInputStream(Files.newInputStream(archive))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                Path target = root.resolve(entry.getName()).normalize();
                if (!target.startsWith(root)) throw new IOException("Portable entry escapes fixture root");
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(zip, target);
                }
            }
        }
    }

    private static void move(Path source, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        Files.move(source, target);
    }

    private static Map<Path, String> files(Path root) throws Exception {
        var result = new TreeMap<Path, String>();
        try (var paths = Files.walk(root)) {
            for (Path file : paths.filter(Files::isRegularFile).toList()) {
                Path relative = root.relativize(file);
                if (!relative.equals(Path.of("logs/updater.log"))) result.put(relative, digest(file));
            }
        }
        return result;
    }

    private static void verifyFiles(Path root, Map<Path, String> expected, String action) throws Exception {
        var actual = files(root);
        var differences = new TreeSet<>(expected.keySet());
        differences.addAll(actual.keySet());
        differences.removeIf(path -> Objects.equals(expected.get(path), actual.get(path)));
        check(differences.isEmpty(), action + " changed unexpected files: " + differences);
        for (String name : List.of(JOURNAL, BACKUP, STAGE, JOURNAL + ".tmp")) {
            check(!Files.exists(root.resolve(name)), action + " left " + name);
        }
    }

    private static void interruptedBackup(Path root, Map<Path, String> original) throws Exception {
        Files.writeString(root.resolve(JOURNAL), "BACKUP\n");
        for (String name : MANAGED.subList(0, 2)) {
            move(root.resolve(name), root.resolve(BACKUP).resolve(name));
        }
        DesktopUpdater.recover(root);
        verifyFiles(root, original, "Interrupted backup recovery");
    }

    private static void interruptInstall(Path root, byte[] archive) throws IOException {
        Path stage = root.resolve(STAGE);
        DesktopUpdater.installZip(archive, stage);
        Files.writeString(root.resolve(JOURNAL), "BACKUP\n");
        for (String name : MANAGED) move(root.resolve(name), root.resolve(BACKUP).resolve(name));
        Files.writeString(root.resolve(JOURNAL), "INSTALL\n");
        for (String name : MANAGED.subList(0, 2)) move(stage.resolve(name), root.resolve(name));
    }

    private static void interruptedRecovery(Path root, byte[] archive, Map<Path, String> original,
                                            Path previousBootstrap) throws Exception {
        interruptInstall(root, archive);
        // Fail after the updater has moved the game, bootstrap and version out of backup.
        Path blocker = root.resolve("assets");
        Files.delete(blocker); // All managed assets are in the backup. The parent is empty.
        Files.writeString(blocker, "fixture obstacle to restoring assets/game");
        boolean interrupted = false;
        try {
            DesktopUpdater.recover(root);
        } catch (IOException expected) {
            interrupted = true;
        }
        check(interrupted && Files.exists(root.resolve(JOURNAL))
                && !Files.exists(root.resolve(BACKUP).resolve("MaleficVeil.jar"))
                && digest(root.resolve("MaleficVeil.jar")).equals(original.get(Path.of("MaleficVeil.jar"))),
            "I/O failure did not interrupt recovery after the original game was restored");
        Files.delete(blocker);
        // A restart can run the prior bootstrap after rollback restores it.
        try (var loader = new URLClassLoader(new URL[]{previousBootstrap.toUri().toURL()},
                ClassLoader.getPlatformClassLoader())) {
            var recover = loader.loadClass("veil.DesktopUpdater").getDeclaredMethod("recover", Path.class);
            recover.setAccessible(true);
            recover.invoke(null, root);
        }
        verifyFiles(root, original, "Repeated interrupted-install recovery");
    }

    private static void delete(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("Usage: PackagedUpdateRecoveryTest "
            + "<previous-portable.zip> <published-portable-sha256> <target-ota.zip> <target-update.properties>");
        Path previous = Path.of(args[0]);
        Path target = Path.of(args[2]);
        check(args[1].matches("[0-9a-f]{64}") && args[1].equals(digest(previous)),
            "Previous portable SHA-256 differs from its published digest");
        Properties metadata = new Properties();
        try (InputStream input = Files.newInputStream(Path.of(args[3]))) {
            metadata.load(input);
        }
        String version = metadata.getProperty("version", "");
        String checksum = metadata.getProperty("sha256", "");
        check(version.matches("[0-9a-f]{40}")
                && metadata.getProperty("archive", "").equals("MaleficVeil-" + version.substring(0, 12) + ".zip")
                && target.getFileName().toString().equals(metadata.getProperty("archive"))
                && checksum.matches("[0-9a-f]{64}"), "Invalid target version or archive metadata");
        byte[] archive = Files.readAllBytes(target);
        check(checksum.equals(DesktopUpdater.sha256(archive)), "Target OTA SHA-256 mismatch");

        Path scratch = Files.createTempDirectory("veil-packaged-update-");
        try {
            Path root = Files.createDirectory(scratch.resolve("installed"));
            unpackPortable(previous, root);
            String oldVersion = DesktopUpdater.installed(root);
            check(oldVersion.matches("[0-9a-f]{40}") && !oldVersion.equals(version)
                && previous.getFileName().toString().equals("MaleficVeil-desktop-"
                    + oldVersion.substring(0, 12) + ".zip"), "Wrong previous desktop build");
            Path save = root.resolve("worlds/older-save/state.dat");
            Files.createDirectories(save.getParent());
            Files.write(save, new byte[]{0, 13, 10, -1});
            var original = files(root);
            Path previousBootstrap = Files.copy(root.resolve("updater.jar"), scratch.resolve("boot.jar"));

            interruptedBackup(root, original);
            interruptInstall(root, archive);
            DesktopUpdater.recover(root);
            verifyFiles(root, original, "Interrupted-install recovery");
            interruptedRecovery(root, archive, original, previousBootstrap);

            Path extracted = scratch.resolve("expected");
            DesktopUpdater.installZip(archive, extracted);
            var upgraded = new TreeMap<>(original);
            upgraded.keySet().removeIf(path -> MANAGED.stream().anyMatch(path::startsWith));
            upgraded.putAll(files(extracted));
            DesktopUpdater.applyVerified(root, archive, version);
            verifyFiles(root, upgraded, "Genuine portable upgrade");
            // A completed journal can precede cleanup of its now-obsolete staging files.
            Files.copy(root.resolve("version.txt"),
                Files.createDirectories(root.resolve(STAGE)).resolve("version.txt"));
            Files.createDirectories(root.resolve(BACKUP));
            DesktopUpdater.recover(root);
            verifyFiles(root, upgraded, "Post-commit cleanup restart");
            System.out.println("PASS DESKTOP_PACKAGED_UPDATE " + oldVersion + " -> " + version
                + " recovery=backup,install,repeat,cleanup managedFilesAndSaveBytes=verified otaSha256=" + checksum);
        } finally {
            delete(scratch);
        }
    }
}
