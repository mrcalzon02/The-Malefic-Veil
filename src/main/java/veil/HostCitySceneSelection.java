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

/** One reviewed edit, pinned to the saved editor revision and verified host recipe. */
public record HostCitySceneSelection(HostCitySceneManifest manifest, CitySceneEdit edit, String resultRevision) {
    public static final int MAX_BYTES = 1024;
    public static final String FILE_NAME = "city-A.selection";
    private static final String FACADE_FORMAT = "malefic-city-a-selection-v1";
    private static final String OPENING_FORMAT = "malefic-city-a-selection-v2";
    private static final String OPENING_OPERATION = "south-door-east-one-metre";
    private static final String PARCEL_FORMAT = "malefic-city-a-selection-v3";
    private static final String PARCEL_OPERATION = "fit-reference-kits";
    private static final String LOCK_NAME = ".city-A-selection.lock";

    public HostCitySceneSelection {
        Objects.requireNonNull(manifest, "plot review manifest");
        Objects.requireNonNull(edit, "reviewed city edit");
        if (!manifest.plot().equals(edit.plot()))
            throw new IllegalArgumentException("City edit has a different plot than the review");
        if (edit instanceof CityOpeningEdit || edit instanceof CityParcelFit) {
            if (resultRevision == null || !resultRevision.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Expected a SHA-256 result for the approved city edit");
        } else if (resultRevision != null) {
            throw new IllegalArgumentException("Facade v1 receipts have no result revision");
        }
    }

    public HostCitySceneSelection(HostCitySceneManifest manifest, CityFacadeEdit edit) {
        this(manifest, edit, null);
    }

    public static HostCitySceneSelection prepare(WorldCreationConfig config, World baseline,
            HostCitySceneManifest manifest, CitySceneEdit edit) throws IOException {
        if (manifest == null || edit == null || !manifest.plot().equals(edit.plot()))
            throw new IOException("Select a City A edit on the reviewed plot");
        manifest.validate(config, baseline, manifest.editorRevision());
        World applied = apply(baseline, edit);
        return new HostCitySceneSelection(manifest, edit, resultRevision(applied, edit));
    }

    public void validate(WorldCreationConfig config, World baseline) throws IOException {
        resolve(config, baseline);
    }

    public void validate(UUID worldId, World baseline) throws IOException {
        resolve(worldId, baseline);
    }

    public World resolve(WorldCreationConfig config, World baseline) throws IOException {
        checkIdentity(config);
        return resolve(config.worldId(), baseline);
    }

    /** Derive the exact world a host or client may use after verifying the receipt. */
    public World resolve(UUID worldId, World baseline) throws IOException {
        manifest.validate(worldId, baseline, manifest.editorRevision());
        World applied = apply(baseline, edit);
        if (!Objects.equals(resultRevision, resultRevision(applied, edit)))
            throw new IOException(edit instanceof CityOpeningEdit
                ? "Approved south doorway result revision changed"
                : "Fitted City A parcel result revision changed");
        return applied;
    }

    private static World apply(World baseline, CitySceneEdit edit) throws IOException {
        if (edit instanceof CityFacadeEdit facade
                && !CityFacadeEdit.allowedBays(baseline, facade.plot()).contains(facade))
            throw new IOException("Facade replacement does not match an approved bay of this plot");
        if (edit instanceof CityOpeningEdit opening
                && CityOpeningEdit.approved(baseline, opening.plot()).filter(opening::equals).isEmpty())
            throw new IOException("South doorway does not match the approved opening of this plot");
        if (edit instanceof CityParcelFit fit
                && CityParcelFit.approved(baseline, fit.widenedSouthDoor()).isEmpty())
            throw new IOException("The reference shop and freight parcels are unavailable in this city");
        try {
            return new World(baseline.seed, baseline.city.version(), edit);
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            throw new IOException("Could not apply reviewed City A edit", invalid);
        }
    }

    private static String resultRevision(World applied, CitySceneEdit edit) throws IOException {
        try {
            if (edit instanceof CityOpeningEdit opening) return opening.recipeRevision(applied);
            if (edit instanceof CityParcelFit fit) return fit.recipeRevision(applied);
            return null;
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            throw new IOException("Could not verify the applied City A edit", invalid);
        }
    }

    public boolean widensSouthDoor() {
        return edit instanceof CityOpeningEdit
            || edit instanceof CityParcelFit fit && fit.widenedSouthDoor();
    }

    private void checkIdentity(WorldCreationConfig config) throws IOException {
        if (config == null || !manifest.worldId().equals(config.worldId())
                || manifest.seed() != config.seed() || manifest.layout() != config.cityLayout())
            throw new IOException("City A selection belongs to a different saved world");
    }

    public byte[] encode() {
        String review = "\nmanifest=" + Base64.getEncoder().encodeToString(manifest.encode());
        String content;
        if (edit instanceof CityFacadeEdit facade) {
            content = FACADE_FORMAT + review + "\nlevel=" + facade.level() + "\nside=" + facade.side()
                + "\nbay=" + facade.bay() + "\nexpected=" + facade.expectedModel()
                + "\nreplacement=" + facade.replacementModel() + "\n";
        } else if (edit instanceof CityParcelFit fit) {
            content = PARCEL_FORMAT + review + "\noperation=" + PARCEL_OPERATION
                + "\nsouth-door=" + (fit.widenedSouthDoor() ? "widened" : "seeded")
                + "\nresult=" + resultRevision + "\n";
        } else {
            content = OPENING_FORMAT + review + "\noperation=" + OPENING_OPERATION
                + "\nresult=" + resultRevision + "\n";
        }
        return content.getBytes(StandardCharsets.US_ASCII);
    }

    public String revision() { return HostCitySceneManifest.digest(encode()); }

    public static HostCitySceneSelection read(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES)
            throw new IOException("Missing or oversized City A selection");
        String[] fields = new String(bytes, StandardCharsets.US_ASCII).split("\n", -1);
        boolean facade = fields.length == 8 && FACADE_FORMAT.equals(fields[0]);
        boolean opening = fields.length == 5 && OPENING_FORMAT.equals(fields[0]);
        boolean fit = fields.length == 6 && PARCEL_FORMAT.equals(fields[0]);
        if (!facade && !opening && !fit) throw new IOException("Unknown or malformed City A selection");
        try {
            byte[] review = Base64.getDecoder().decode(value(fields[1], "manifest"));
            HostCitySceneManifest manifest = HostCitySceneManifest.read(new ByteArrayInputStream(review));
            HostCitySceneSelection selection;
            if (facade) {
                var edit = new CityFacadeEdit(manifest.plot(), Integer.parseInt(value(fields[2], "level")),
                    CityLayout.Side.valueOf(value(fields[3], "side")), Integer.parseInt(value(fields[4], "bay")),
                    value(fields[5], "expected"), value(fields[6], "replacement"));
                selection = new HostCitySceneSelection(manifest, edit);
            } else if (fit) {
                if (!PARCEL_OPERATION.equals(value(fields[2], "operation")))
                    throw new IllegalArgumentException("Unsupported City A parcel fit operation");
                boolean widened = switch (value(fields[3], "south-door")) {
                    case "seeded" -> false;
                    case "widened" -> true;
                    default -> throw new IllegalArgumentException("Unsupported shop door for the City A fit");
                };
                selection = new HostCitySceneSelection(manifest, new CityParcelFit(widened),
                    value(fields[4], "result"));
            } else {
                if (!OPENING_OPERATION.equals(value(fields[2], "operation")))
                    throw new IllegalArgumentException("Unsupported City A opening operation");
                selection = new HostCitySceneSelection(manifest, new CityOpeningEdit(manifest.plot()),
                    value(fields[3], "result"));
            }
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
            if (prior != null && prior.widensSouthDoor() && (next == null || !next.widensSouthDoor())) {
                // The stopped host's exact ledger must fit the narrower door
                // before the selected receipt can change.
                try (var lease = CityOpeningHostLease.acquire(directory)) {
                    World sealed = new World(config.seed(), config.cityLayout(), next == null ? null : next.edit());
                    try {
                        HostCheckpoint.verifyGeometry(new ArenaSystems(sealed, config.hardcore()), directory);
                    } catch (IOException blocked) {
                        throw new IOException("The latest saved world does not fit the narrower doorway. "
                            + "Reopen the widened world, move any occupants clear, save, and stop the host.", blocked);
                    }
                    installSelection(path, next, current);
                }
            } else {
                installSelection(path, next, current);
            }
        }
    }

    private static void installSelection(Path path, HostCitySceneSelection next, String current)
            throws IOException {
        if (next == null) Files.delete(path);
        else if (!next.revision().equals(current)) writeAtomic(path, next.encode());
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
