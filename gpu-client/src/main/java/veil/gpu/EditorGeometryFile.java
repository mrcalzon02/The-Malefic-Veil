package veil.gpu;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import veil.CityEditorParts;
import veil.gpu.MaleficEditorProject.Placement;
import veil.gpu.MaleficEditorProject.Snapshot;

/** Versioned, revision-checked City A overlay file. Source water and host saves are separate. */
final class EditorGeometryFile {
    static final int MAX_PLACEMENTS = 2048;
    static final int ID_LIMIT = 10_000_000;
    static final int MAX_FILE_BYTES = 2_097_152;
    private static final String FORMAT = "2";
    private static final String LOCK_NAME = "city-A.geometry.lock";
    private final Path path;
    private final Path legacy;
    private final EditorSceneIdentity identity;
    private final Set<String> models;

    EditorGeometryFile(Path root, EditorSceneIdentity identity, Set<String> models) {
        this.identity = identity;
        this.models = Set.copyOf(models);
        Path base = root.toAbsolutePath().normalize();
        path = identity.geometryPath(base);
        legacy = identity.legacyPath(base);
    }

    Path path() { return path; }
    Path legacyPath() { return legacy; }

    record Document(Snapshot snapshot, String revision) {}

    boolean legacyExists() {
        return Files.isRegularFile(legacy, LinkOption.NOFOLLOW_LINKS);
    }

    Document read() throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null;
        return decode(loadProperties(path), identity, models);
    }

    private static Document decode(Properties fields, EditorSceneIdentity identity, Set<String> models)
            throws IOException {
        if (!FORMAT.equals(fields.getProperty("format"))
                || !identity.worldId().toString().equals(fields.getProperty("worldId"))
                || !Integer.toString(identity.layout().id()).equals(fields.getProperty("layout"))
                || !Long.toString(identity.seed()).equals(fields.getProperty("seed"))) {
            throw new IOException("Geometry belongs to a different world or city layout, or uses an unsupported format");
        }
        Snapshot data = parseSnapshot(fields, 7, models);
        String revision = digest(canonical(identity, data).getBytes(StandardCharsets.UTF_8));
        if (!revision.equals(fields.getProperty("revision"))) {
            throw new IOException("Geometry revision does not match its content");
        }
        return new Document(data, revision);
    }

    Snapshot readLegacy() throws IOException {
        Properties fields = loadProperties(legacy);
        if (!"1".equals(fields.getProperty("format"))
                || !Long.toString(identity.seed()).equals(fields.getProperty("seed"))) {
            throw new IOException("Legacy geometry uses a different seed or file format");
        }
        return parseSnapshot(fields, 4, models);
    }

    void validate(Snapshot candidate) {
        validate(candidate, models);
    }

    private static void validate(Snapshot candidate, Set<String> models) {
        if (candidate.placements().size() > MAX_PLACEMENTS
                || candidate.nextId() < 1 || candidate.nextId() > ID_LIMIT) {
            throw new IllegalArgumentException("Editor document exceeds safe size");
        }
        Set<String> ids = new HashSet<>();
        Set<CityEditorParts.Socket> sockets = new HashSet<>();
        for (Placement item : candidate.placements()) {
            if (item == null || item.id() == null || !item.id().matches("edit-[1-9][0-9]{0,8}")
                    || item.model() == null || !item.model().matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
                    || (models != null && !models.contains(item.model()))
                    || !Double.isFinite(item.x()) || !Double.isFinite(item.z())
                    || !Double.isFinite(item.yaw()) || !Double.isFinite(item.scale()) || !Double.isFinite(item.elevation())
                    || Math.abs(item.x()) > 8192 || Math.abs(item.z()) > 8192 || Math.abs(item.elevation()) > 512
                    || Math.abs(item.yaw()) > 100_000 || item.scale() < .05 || item.scale() > 12) {
                throw new IllegalArgumentException("Invalid authored model placement");
            }
            if (!ids.add(item.id()) || Integer.parseInt(item.id().substring(5)) >= candidate.nextId()) {
                throw new IllegalArgumentException("Invalid or duplicate editor object ID");
            }
            var part = CityEditorParts.find(item.model());
            if (part != null && !sockets.add(CityEditorParts.socket(part, item.x(), item.z(),
                    item.yaw(), item.scale(), item.elevation()))) {
                throw new IllegalArgumentException("An authored assembly part already occupies this socket");
            }
        }
    }

    private static Properties loadProperties(Path source) throws IOException {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || Files.size(source) > MAX_FILE_BYTES) {
            throw new IOException("Missing or invalid authoring document: " + source.getFileName());
        }
        try (InputStream input = Files.newInputStream(source)) {
            return loadProperties(input);
        }
    }

    private static Properties loadProperties(InputStream input) throws IOException {
        Properties fields = new Properties();
        try {
            fields.load(input);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Corrupt geometry document", invalid);
        }
        return fields;
    }

    private static Snapshot parseSnapshot(Properties fields, int headerFields, Set<String> models)
            throws IOException {
        try {
            int count = Integer.parseInt(fields.getProperty("count", "-1"));
            int next = Integer.parseInt(fields.getProperty("next", "-1"));
            if (count < 0 || count > MAX_PLACEMENTS || fields.size() != headerFields + count * 7) {
                throw new IllegalArgumentException("Invalid geometry field count");
            }
            List<Placement> values = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                String key = "prop." + i + ".";
                values.add(new Placement(fields.getProperty(key + "id"), fields.getProperty(key + "model"),
                    Double.parseDouble(fields.getProperty(key + "x")),
                    Double.parseDouble(fields.getProperty(key + "z")),
                    Double.parseDouble(fields.getProperty(key + "yaw")),
                    Double.parseDouble(fields.getProperty(key + "scale")),
                    Double.parseDouble(fields.getProperty(key + "elevation"))));
            }
            Snapshot snapshot = new Snapshot(values, next);
            validate(snapshot, models);
            return snapshot;
        } catch (RuntimeException invalid) {
            throw new IOException("Invalid saved editor geometry", invalid);
        }
    }

    String revision(Snapshot data) {
        return digest(canonical(identity, data).getBytes(StandardCharsets.UTF_8));
    }

    private static String canonical(EditorSceneIdentity identity, Snapshot data) {
        var out = new StringBuilder()
            .append("format=").append(FORMAT).append('\n')
            .append("worldId=").append(identity.worldId()).append('\n')
            .append("seed=").append(identity.seed()).append('\n')
            .append("layout=").append(identity.layout().id()).append('\n')
            .append("count=").append(data.placements().size()).append('\n')
            .append("next=").append(data.nextId()).append('\n');
        for (int i = 0; i < data.placements().size(); i++) {
            Placement item = data.placements().get(i);
            String key = "prop." + i + ".";
            out.append(key).append("id=").append(item.id()).append('\n')
                .append(key).append("model=").append(item.model()).append('\n')
                .append(key).append("x=").append(item.x()).append('\n')
                .append(key).append("z=").append(item.z()).append('\n')
                .append(key).append("yaw=").append(item.yaw()).append('\n')
                .append(key).append("scale=").append(item.scale()).append('\n')
                .append(key).append("elevation=").append(item.elevation()).append('\n');
        }
        return out.toString();
    }

    private static byte[] withRevision(String geometry, String revision) {
        return (geometry + "revision=" + revision + "\n").getBytes(StandardCharsets.UTF_8);
    }

    /** Read the saved file itself, so a review never normalizes unreviewed bytes. */
    byte[] reviewBytes(String expectedRevision) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_FILE_BYTES)
            throw new IOException("Missing or oversized saved geometry for review");
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_FILE_BYTES + 1);
            verifyReviewBytes(bytes, identity, expectedRevision, models);
            return bytes;
        }
    }

    @FunctionalInterface
    interface SavedReviewUse { void apply(byte[] exactGeometry) throws IOException; }

    /** Hold the ordinary editor save lock until the caller finishes its explicit selection. */
    void useSavedReview(String expectedRevision, SavedReviewUse use) throws IOException {
        synchronized (EditorGeometryFile.class) {
            try (FileChannel channel = FileChannel.open(path.resolveSibling(LOCK_NAME),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 FileLock lock = channel.lock()) {
                use.apply(reviewBytes(expectedRevision));
            }
        }
    }

    /** Bundle decoding verifies canonical bytes even without a live palette. */
    static void verifyReviewBytes(byte[] bytes, EditorSceneIdentity identity, String expectedRevision)
            throws IOException {
        verifyReviewBytes(bytes, identity, expectedRevision, null);
    }

    private static void verifyReviewBytes(byte[] bytes, EditorSceneIdentity identity,
            String expectedRevision, Set<String> models) throws IOException {
        if (bytes.length == 0 || bytes.length > MAX_FILE_BYTES)
            throw new IOException("Missing or oversized City A review geometry");
        Document document = decode(loadProperties(new ByteArrayInputStream(bytes)), identity, models);
        if (!document.revision().equals(expectedRevision))
            throw new IOException("City A review does not match the saved geometry revision");
        String prefix = canonical(identity, document.snapshot());
        byte[] canonicalBytes = withRevision(prefix, document.revision());
        if (!Arrays.equals(canonicalBytes, bytes))
            throw new IOException("City A review geometry is not canonical");
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** Serialize in-process saves, then hold a persistent sibling lock across comparison and rename. */
    String write(Snapshot data, String expectedOnDisk) throws IOException {
        validate(data);
        synchronized (EditorGeometryFile.class) {
            Files.createDirectories(path.getParent());
            Path lockPath = path.resolveSibling(LOCK_NAME);
            try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 FileLock lock = channel.lock()) {
                Document onDisk = read();
                String diskRevision = onDisk == null ? null : onDisk.revision();
                if (!Objects.equals(expectedOnDisk, diskRevision)) {
                    throw new IOException("Geometry changed on disk. Reload before saving.");
                }
                String canonical = canonical(identity, data);
                String revision = digest(canonical.getBytes(StandardCharsets.UTF_8));
                if (!revision.equals(diskRevision)) {
                    saveAtomic(withRevision(canonical, revision));
                }
                return revision;
            }
        }
    }

    private void saveAtomic(byte[] bytes) throws IOException {
        Path temporary = Files.createTempFile(path.getParent(), ".geometry-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
