package veil;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;

/** Exclusive host lifetime and offline doorway rollback use the same persistent lock file. */
final class CityOpeningHostLease implements AutoCloseable {
    static final String FILE_NAME = ".city-A-opening-host.lock";

    // Never open a second descriptor for a locally held lock. Some systems release
    // the process's file locks when any descriptor for that file is closed.
    private static final Set<Path> HELD = new HashSet<>();

    private final Path file;
    private final FileChannel channel;

    private CityOpeningHostLease(Path file, FileChannel channel) {
        this.file = file;
        this.channel = channel;
    }

    static boolean required(WorldCreationConfig creation) {
        return creation != null && creation.seed() == 20261020L
            && creation.cityLayout() == CityLayout.Version.FRONTAGE;
    }

    static synchronized CityOpeningHostLease acquire(Path worldDirectory) throws IOException {
        Path file = worldDirectory.toRealPath().resolve(FILE_NAME);
        if (!HELD.add(file)) throw busy(null);
        FileChannel channel = null;
        try {
            channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
            try {
                if (channel.tryLock() == null) throw busy(null);
            } catch (OverlappingFileLockException overlap) {
                throw busy(overlap);
            }
            return new CityOpeningHostLease(file, channel);
        } catch (IOException | RuntimeException | Error failure) {
            try {
                if (channel != null) channel.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            } finally {
                HELD.remove(file);
            }
            throw failure;
        }
    }

    private static IOException busy(Throwable cause) {
        return new IOException("City A world is busy. Stop the current host or finish the doorway change first.", cause);
    }

    @Override public void close() throws IOException {
        synchronized (CityOpeningHostLease.class) {
            if (!channel.isOpen()) return;
            try {
                channel.close();
            } finally {
                HELD.remove(file);
            }
        }
    }
}
