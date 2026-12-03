package veil.gpu;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Objects;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import veil.HostCitySceneManifest;
import veil.HostCitySceneSelection;

/** Exact local review artifact, separate from host selection and install. */
final class CitySceneReviewBundle {
    static final String MANIFEST_NAME = "host-city-scene.manifest";
    static final String GEOMETRY_NAME = "city-A.properties";
    private static final String LOCK_NAME = ".city-scene-review.lock";
    private static final int MANIFEST_LIMIT = 512;
    private static final int ARCHIVE_LIMIT = EditorGeometryFile.MAX_FILE_BYTES + MANIFEST_LIMIT
        + HostCitySceneSelection.MAX_BYTES + 1024;
    private static final LocalDateTime ENTRY_TIME = LocalDateTime.of(2000, 1, 1, 0, 0);

    record Bundle(HostCitySceneManifest manifest, byte[] geometryDocument, HostCitySceneSelection selection) {
        Bundle {
            Objects.requireNonNull(manifest);
            geometryDocument = geometryDocument.clone();
        }

        @Override public byte[] geometryDocument() { return geometryDocument.clone(); }
    }

    private CitySceneReviewBundle() {}

    static Bundle read(Path path) throws IOException {
        byte[] archive = archiveBytes(path);
        var input = new ByteArrayInputStream(archive);
        Bundle bundle;
        try (var zip = new ZipInputStream(input)) {
            byte[] manifestBytes = entry(zip, MANIFEST_NAME, MANIFEST_LIMIT);
            byte[] geometry = entry(zip, GEOMETRY_NAME, EditorGeometryFile.MAX_FILE_BYTES);
            HostCitySceneSelection selection = null;
            var optional = zip.getNextEntry();
            if (optional != null) {
                selection = HostCitySceneSelection.read(entry(zip, optional,
                    HostCitySceneSelection.FILE_NAME, HostCitySceneSelection.MAX_BYTES));
                if (zip.getNextEntry() != null) throw new IOException("Unexpected entry in City A review ZIP");
            }
            var manifest = HostCitySceneManifest.read(new ByteArrayInputStream(manifestBytes));
            bundle = checked(manifest, geometry, selection);
        } catch (IllegalArgumentException malformed) {
            throw new IOException("Malformed City A review ZIP", malformed);
        }
        // Recreating the bounded ZIP checks the central directory, all entry
        // metadata and the absence of extra data, not only the local headers.
        if (!Arrays.equals(archive, encode(bundle)))
            throw new IOException("City A review ZIP is not canonical");
        return bundle;
    }

    static void write(Path selected, HostCitySceneManifest manifest,
                      byte[] geometryDocument) throws IOException {
        writeArchive(selected, checked(manifest, geometryDocument, null));
    }

    static void writeFacade(Path selected, HostCitySceneSelection selection,
                            byte[] geometryDocument) throws IOException {
        if (selection == null) throw new IOException("No City A facade review selection");
        writeArchive(selected, checked(selection.manifest(), geometryDocument, selection));
    }

    private static synchronized void writeArchive(Path selected, Bundle bundle) throws IOException {
        byte[] archive = encode(bundle);
        Path target = selected.toAbsolutePath().normalize();
        Path parent = target.getParent();
        if (parent == null || LOCK_NAME.equalsIgnoreCase(target.getFileName().toString()))
            throw new IOException("Choose a file name for the City A review ZIP");

        Files.createDirectories(parent);
        Path lockPath = parent.resolve(LOCK_NAME);
        // Keep the inode in place across exports so separate cooperating
        // processes cannot acquire locks on different files for this directory.
        try (FileChannel guard = FileChannel.open(lockPath, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             FileLock lock = guard.lock()) {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (Arrays.equals(archive, archiveBytes(target))) return;
                throw new IOException("A different file already occupies the City A review path");
            }
            Path staged = Files.createTempFile(parent, ".city-scene-review-", ".tmp");
            try {
                try (FileChannel output = FileChannel.open(staged, StandardOpenOption.WRITE)) {
                    ByteBuffer bytes = ByteBuffer.wrap(archive);
                    while (bytes.hasRemaining()) output.write(bytes);
                    output.force(true);
                }
                Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(staged);
            }
        }
    }

    private static Bundle checked(HostCitySceneManifest manifest, byte[] geometry,
                                  HostCitySceneSelection selection) throws IOException {
        if (manifest == null || geometry == null || geometry.length > EditorGeometryFile.MAX_FILE_BYTES)
            throw new IOException("Missing or oversized City A review document");
        if (selection != null && !manifest.equals(selection.manifest()))
            throw new IOException("City A review manifest does not match its facade selection");
        Bundle bundle = new Bundle(manifest, geometry, selection);
        var identity = new EditorSceneIdentity(manifest.worldId(), manifest.seed(), manifest.layout(), true);
        EditorGeometryFile.verifyReviewBytes(bundle.geometryDocument, identity, manifest.editorRevision());
        return bundle;
    }

    private static byte[] encode(Bundle bundle) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            addEntry(zip, MANIFEST_NAME, bundle.manifest.encode());
            addEntry(zip, GEOMETRY_NAME, bundle.geometryDocument);
            if (bundle.selection() != null)
                addEntry(zip, HostCitySceneSelection.FILE_NAME, bundle.selection().encode());
        }
        if (bytes.size() > ARCHIVE_LIMIT) throw new IOException("City A review ZIP exceeds its size limit");
        return bytes.toByteArray();
    }

    private static void addEntry(ZipOutputStream zip, String name, byte[] bytes) throws IOException {
        CRC32 checksum = new CRC32();
        checksum.update(bytes);
        var entry = new ZipEntry(name);
        entry.setTimeLocal(ENTRY_TIME);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(bytes.length);
        entry.setCompressedSize(bytes.length);
        entry.setCrc(checksum.getValue());
        zip.putNextEntry(entry);
        zip.write(bytes);
        zip.closeEntry();
    }

    private static byte[] entry(ZipInputStream zip, String expected, int limit) throws IOException {
        return entry(zip, zip.getNextEntry(), expected, limit);
    }

    private static byte[] entry(ZipInputStream zip, ZipEntry found, String expected, int limit)
            throws IOException {
        if (found == null || !expected.equals(found.getName()))
            throw new IOException("Expected City A review ZIP entry: " + expected);
        long size = found.getSize();
        if (found.getMethod() != ZipEntry.STORED || size <= 0 || size > limit
                || found.getCompressedSize() != size)
            throw new IOException("Invalid City A review entry method or size: " + expected);
        byte[] bytes = zip.readNBytes((int) size + 1);
        if (bytes.length != size) throw new IOException("Truncated City A review document: " + expected);
        return bytes;
    }

    private static byte[] archiveBytes(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > ARCHIVE_LIMIT)
            throw new IOException("Missing or oversized City A review ZIP");
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(ARCHIVE_LIMIT + 1);
            if (bytes.length > ARCHIVE_LIMIT) throw new IOException("City A review ZIP exceeds its size limit");
            return bytes;
        }
    }
}
