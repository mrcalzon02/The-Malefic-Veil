package veil;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;

/** One reviewed facade choice, pinned to an exact saved city recipe and editor revision. */
public record HostCitySceneSelection(HostCitySceneManifest manifest, CityFacadeEdit edit) {
    public static final int MAX_BYTES = 1024;
    public static final String FILE_NAME = "city-A.selection";
    private static final String FORMAT = "malefic-city-a-selection-v1";
    private static final String LOCK_NAME = ".city-A-selection.lock";

    public HostCitySceneSelection {
        Objects.requireNonNull(manifest, "plot review manifest");
        Objects.requireNonNull(edit, "facade edit");
        if (!manifest.plot().equals(edit.plot()))
            throw new IllegalArgumentException("Facade edit has a different plot than the review");
    }

    public static HostCitySceneSelection prepare(WorldCreationConfig config, World baseline,
            HostCitySceneManifest manifest, CityFacadeEdit edit) throws IOException {
        HostCitySceneSelection selection;
        try {
            selection = new HostCitySceneSelection(manifest, edit);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new IOException("Invalid City A facade selection", invalid);
        }
        selection.validate(config, baseline);
        return selection;
    }

    public void validate(WorldCreationConfig config, World baseline) throws IOException {
        checkIdentity(config);
        validate(config.worldId(), baseline);
    }

    /** The remote client checks the same baseline using the world identity in the greeting. */
    public void validate(UUID worldId, World baseline) throws IOException {
        manifest.validate(worldId, baseline, manifest.editorRevision());
        if (!CityFacadeEdit.allowedBays(baseline, edit.plot()).contains(edit))
            throw new IOException("Facade replacement does not match an approved bay of this plot");
    }

    private void checkIdentity(WorldCreationConfig config) throws IOException {
        if (config == null || !manifest.worldId().equals(config.worldId())
                || manifest.seed() != config.seed() || manifest.layout() != config.cityLayout())
            throw new IOException("City A selection belongs to a different saved world");
    }

    public byte[] encode() {
        String content = FORMAT + "\nmanifest=" + Base64.getEncoder().encodeToString(manifest.encode())
            + "\nlevel=" + edit.level() + "\nside=" + edit.side() + "\nbay=" + edit.bay()
            + "\nexpected=" + edit.expectedModel() + "\nreplacement=" + edit.replacementModel() + "\n";
        return content.getBytes(StandardCharsets.US_ASCII);
    }

    public String revision() { return HostCitySceneManifest.digest(encode()); }

    public static HostCitySceneSelection read(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES)
            throw new IOException("Missing or oversized City A selection");
        String[] fields = new String(bytes, StandardCharsets.US_ASCII).split("\n", -1);
        if (fields.length != 8 || !FORMAT.equals(fields[0]))
            throw new IOException("Unknown or malformed City A selection");
        try {
            byte[] review = Base64.getDecoder().decode(value(fields[1], "manifest"));
            HostCitySceneManifest manifest = HostCitySceneManifest.read(new ByteArrayInputStream(review));
            CityFacadeEdit edit = new CityFacadeEdit(manifest.plot(), Integer.parseInt(value(fields[2], "level")),
                CityLayout.Side.valueOf(value(fields[3], "side")), Integer.parseInt(value(fields[4], "bay")),
                value(fields[5], "expected"), value(fields[6], "replacement"));
            var selection = new HostCitySceneSelection(manifest, edit);
            if (!Arrays.equals(bytes, selection.encode()))
                throw new IOException("City A selection is not canonical");
            return selection;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid City A selection", invalid);
        }
    }

    private static String value(String field, String key) {
        if (!field.startsWith(key + "=")) throw new IllegalArgumentException("Expected field " + key);
        return field.substring(key.length() + 1);
    }

    /** Read the selection at host boot. A malformed receipt is an error rather than an empty selection. */
    public static HostCitySceneSelection load(WorldCreationConfig config) throws IOException {
        return readActive(config, config.directory().resolve(FILE_NAME));
    }

    private static HostCitySceneSelection readActive(WorldCreationConfig config, Path path)
            throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException absent) {
            return null;
        }
        if (!attributes.isRegularFile() || attributes.size() > MAX_BYTES)
            throw new IOException("Invalid City A selection file");
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            var selection = read(input.readNBytes(MAX_BYTES + 1));
            selection.checkIdentity(config);
            return selection;
        }
    }

    /** Select a reviewed edit for the next host start. Null expects no active selection. */
    public void activate(WorldCreationConfig config, World baseline, String expectedActiveRevision)
            throws IOException {
        validate(config, baseline);
        change(config, expectedActiveRevision, this);
    }

    /** Restore the seeded city on next start while preserving the original review archive. */
    public static void clear(WorldCreationConfig config, String expectedActiveRevision)
            throws IOException {
        if (expectedActiveRevision == null) throw new IOException("Select a City A revision to clear");
        change(config, expectedActiveRevision, null);
    }

    private static synchronized void change(WorldCreationConfig config, String expectedRevision,
            HostCitySceneSelection next) throws IOException {
        Path directory = config.directory();
        if (!config.equals(WorldCreationConfig.load(directory)))
            throw new IOException("Saved world changed, reopen it before selecting a scene");
        Path path = directory.resolve(FILE_NAME);
        try (FileChannel guard = FileChannel.open(directory.resolve(LOCK_NAME), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             FileLock lock = guard.lock()) {
            var prior = readActive(config, path);
            String current = prior == null ? null : prior.revision();
            if (!Objects.equals(current, expectedRevision))
                throw new IOException("City A selection changed, confirm against the current revision");
            if (next == null) Files.delete(path);
            else if (!next.revision().equals(current)) writeAtomic(path, next.encode());
        }
    }

    private static void writeAtomic(Path path, byte[] bytes) throws IOException {
        Path pending = Files.createTempFile(path.getParent(), ".city-A-selection-", ".tmp");
        try {
            try (FileChannel output = FileChannel.open(pending, StandardOpenOption.WRITE)) {
                ByteBuffer content = ByteBuffer.wrap(bytes);
                while (content.hasRemaining()) output.write(content);
                output.force(true);
            }
            Files.move(pending, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }
}
