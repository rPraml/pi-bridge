package dev.praml.pibridge;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/**
 * Permanently bind an administrator's shared account group to a single canonical task queue.
 */
final class QuotaRegistry {
    private QuotaRegistry() {
    }

    static Path directory(String value) throws IOException {
        var root = Path.of(value);
        if (!root.isAbsolute() || !root.equals(root.toRealPath()) || !Files.isDirectory(root, NOFOLLOW_LINKS)) {
            throw new IOException("invalid quota registry path");
        }
        if (mode(root) != 0040700 || !Files.getOwner(root, NOFOLLOW_LINKS).equals(Files.getOwner(Path.of("/proc/self")))) {
            throw new IOException("invalid private quota registry");
        }
        return root;
    }

    private static int mode(Path path) throws IOException {
        return (int) Files.getAttribute(path, "unix:mode", NOFOLLOW_LINKS);
    }

    static void bind(Path root, String group, String queue, boolean create) throws IOException {
        if (!group.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}") || !queue.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("invalid quota group or queue scope");
        }
        var file = root.resolve("group-" + group);
        byte[] expected = (queue + "\n").getBytes(StandardCharsets.US_ASCII);
        if (create) {
            try {
                Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                try (var out = FileChannel.open(file, WRITE, NOFOLLOW_LINKS)) {
                    var data = ByteBuffer.wrap(expected);
                    while (data.hasRemaining()) {
                        out.write(data);
                    }
                    out.force(true);
                }
                try (var dir = FileChannel.open(root, READ, NOFOLLOW_LINKS)) {
                    dir.force(true);
                }
            } catch (FileAlreadyExistsException ignored) {
                // An in-progress or torn registration is refused, never stolen or overwritten.
            }
        }
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || mode(file) != 0100600) {
            throw new IOException("quota group registration is missing or invalid");
        }
        int links = (int) Files.getAttribute(file, "unix:nlink", NOFOLLOW_LINKS);
        if (links != 1 || !Files.getOwner(file, NOFOLLOW_LINKS).equals(Files.getOwner(root, NOFOLLOW_LINKS))) {
            throw new IOException("quota group registration is missing or invalid");
        }
        try (var in = Files.newInputStream(file, READ, NOFOLLOW_LINKS)) {
            if (!java.util.Arrays.equals(expected, in.readNBytes(expected.length + 1))) {
                throw new IOException("quota group belongs to another queue or registration is incomplete");
            }
        }
    }
}
