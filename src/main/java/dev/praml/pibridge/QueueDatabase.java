package dev.praml.pibridge;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;
import org.sqlite.SQLiteConfig;

/**
 * SQLite in a dedicated, trusted directory on a local POSIX filesystem.
 */
final class QueueDatabase {
    static final String DB_NAME = "queue.sqlite";
    private static final String LOCK_NAME = "worker.lock";
    private static final String GITHUB_LOCK_NAME = "github.lock";
    private static final Set<Object> JVM_LOCKS = ConcurrentHashMap.newKeySet();

    private final Path directory;

    Path directory() {
        return directory;
    }

    private final String url;

    QueueDatabase(Path requested) throws IOException {
        if (!requested.isAbsolute() || requested.getParent() == null || !requested.equals(requested.normalize())) {
            throw new IllegalArgumentException();
        }
        Path parent = requested.getParent();
        if (parent == null || !parent.equals(parent.toRealPath())) {
            throw new IOException();
        }
        try {
            Files.createDirectory(requested, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (FileAlreadyExistsException ignored) {
            // Existing directories must already be private; never chmod arbitrary paths.
        }
        var attrs = Files.readAttributes(requested, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isDirectory() || !attrs.permissions().equals(PosixFilePermissions.fromString("rwx------"))) {
            throw new IOException();
        }
        directory = requested;
        Path database = createFile(directory.resolve(DB_NAME));
        verifyFile(database);
        for (String name : List.of(DB_NAME + "-journal", DB_NAME + "-wal", DB_NAME + "-shm", LOCK_NAME, GITHUB_LOCK_NAME)) {
            try {
                verifyFile(directory.resolve(name));
            } catch (NoSuchFileException ignored) {
                // Sidecars can come and go between transactions; a new queue has no lock file yet.
            }
        }
        url = "jdbc:sqlite:" + database.toUri().toASCIIString();
    }

    // The inode is visible before createFile closes its descriptor; same-JVM openers must wait for the close.
    private static synchronized Path createFile(Path file) throws IOException {
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (FileAlreadyExistsException ignored) {
            // Another CLI can be opening the same queue; keep the existing inode.
        }
        return file;
    }

    private static Object verifyFile(Path file) throws IOException {
        var attrs = Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        var key = attrs.fileKey();
        Object links = Files.getAttribute(file, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
        boolean privateFile = attrs.permissions().equals(PosixFilePermissions.fromString("rw-------"));
        if (key == null || !attrs.isRegularFile() || !privateFile || !Integer.valueOf(1).equals(links)) {
            throw new IOException();
        }
        return key;
    }

    /**
     * The lock file is never deleted or replaced, including during normal shutdown.
     */
    WorkerLock lockWorker() throws IOException, TaskQueue.Refusal {
        return lock(LOCK_NAME);
    }

    WorkerLock lockGithub() throws IOException, TaskQueue.Refusal {
        return lock(GITHUB_LOCK_NAME);
    }

    private WorkerLock lock(String name) throws IOException, TaskQueue.Refusal {
        Path file = createFile(directory.resolve(name));
        Object key = verifyFile(file);
        // On POSIX, opening and closing another channel to the same inode can release our lock.
        if (!JVM_LOCKS.add(key)) {
            throw TaskQueue.Refusal.Kind.WORKER_LOCKED.error();
        }
        @Nullable FileChannel channel = null;
        boolean locked = false;
        try {
            channel = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            try {
                locked = channel.tryLock() != null;
            } catch (OverlappingFileLockException ignored) {
                // Fail closed on an unexpected alias of the lock file.
            }
            if (!locked) {
                throw TaskQueue.Refusal.Kind.WORKER_LOCKED.error();
            }
            return new WorkerLock(key, channel);
        } finally {
            if (!locked) {
                if (channel != null) {
                    channel.close();
                }
                JVM_LOCKS.remove(key);
            }
        }
    }

    record WorkerLock(Object key, FileChannel channel) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            channel.close();
            JVM_LOCKS.remove(key);
        }
    }

    Connection connect() throws SQLException {
        var config = new SQLiteConfig();
        // SQLite's native busy handler retries lock contention for at most 1s per statement.
        config.setBusyTimeout(1_000);
        config.enforceForeignKeys(true);
        config.setSynchronous(SQLiteConfig.SynchronousMode.FULL);
        return DriverManager.getConnection(url, config.toProperties());
    }
}
