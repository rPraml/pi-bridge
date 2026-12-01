package dev.praml.pibridge;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/**
 * Private Linux checkpoint storage for one task. The administrator must provision the existing
 * canonical 0700 slot, owned by the dedicated bridge/worker UID, on a local filesystem with a
 * hard block AND inode limit (e.g. dedicated filesystem or enforced project quota). Reserve space
 * for retained generations plus a full copy and filesystem overhead. Docker binds, usable-space
 * queries and the post-run logical limits below do not impose quotas. The caller must enforce
 * allocation/reservation across tasks and monitor growth during execution, stopping before limits.
 * Do not use shared, aliased or nested mounts, inherited ACLs granting access, or mutable ancestors.
 * <p>
 * The caller serializes all access under the worker/SQLite generation fence. Mount only the active
 * attempt's workspace, session directory and individual artifact files, never a parent directory
 * or retained generation. Before seal, resume or inspection, reconcile/remove old containers and
 * exclude all writers, including same-UID host processes. This is not a concurrent filesystem
 * sandbox. Do not execute anything in these trees on the host (including Git in the saved checkout).
 * Always use the fixed container cwd /workspace and map Pi's RPC sessionFile to a relative basename
 * only after checking the exact container session mount prefix. On restore open that exact file and
 * confirm Pi's session ID, file, model, thinking, idle state and budget before admitting any prompt.
 * <p>
 * Persist the returned seal only in the fenced SQLite transition, after seal returns. On recovery
 * only that committed seal authorizes resumption. An orphan (even if fully copied or synced) is
 * inspection-only. Never regenerate a lost seal or automatically replay an interrupted attempt.
 * No automatic deletion: stop at the retention limit; owner archives/disposes of private plaintext
 * offline after checking the durable references. Copy preserves ordinary rwx bits, directories,
 * regular bytes and symlink text (never visited); no hard links, special files, xattrs, ACLs,
 * timestamps, sparse extents or processes are preserved. Use a self-contained Git checkout.
 */
final class QuotaCheckpoint {
    static final long FILE_LIMIT = 64L << 20;
    static final long SESSION_LIMIT = 32L << 20;
    static final long DATA_LIMIT = 512L << 20;
    static final int GENERATION_LIMIT = 8;
    private static final int RECORD_LIMIT = 4 << 20;
    private static final int ENTRY_LIMIT = 50_000;
    private static final int DEPTH_LIMIT = 64;
    private static final int LEDGER_LIMIT = 4096;
    private static final Pattern SESSION_ID = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9._-]{0,126}[A-Za-z0-9])?");
    private static final Pattern SESSION_FILE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,199}\\.jsonl");
    private static final Pattern ENTRY_ID = Pattern.compile("[a-zA-Z0-9-]{1,64}");
    private static final Pattern GENERATION = Pattern.compile("[1-9][0-9]{0,18}");
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final JsonMapper JSON = JsonMapper
            .builder(JsonFactory
                    .builder()
                    .disable(JsonFactory.Feature.CANONICALIZE_PROPERTY_NAMES)
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .streamReadConstraints(StreamReadConstraints
                            .builder()
                            .maxNestingDepth(64)
                            .maxTokenCount(262_144)
                            .maxNameLength(256)
                            .maxStringLength(RECORD_LIMIT)
                            .build())
                    .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private static final Set<String> STOPS = Set.of("stop", "length", "toolUse", "error", "aborted");

    private final Path root;
    private final UUID task;
    private final int uid;
    private final long device;

    private QuotaCheckpoint(Path root, UUID task, int uid, long device) {
        this.root = root;
        this.task = task;
        this.uid = uid;
        this.device = device;
    }

    static void checkEmptySlot(Path slot) throws IOException {
        checkSlot(slot);
        try (var entries = Files.newDirectoryStream(slot)) {
            require(!entries.iterator().hasNext(), "new checkpoint slot is not empty");
        }
    }

    static Path newSlot(Path root) throws IOException {
        checkSlot(root);
        var permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        var slot = Files.createTempDirectory(root, "dispatch-", permissions);
        sync(root);
        return slot;
    }

    static void checkSlot(Path slot) throws IOException {
        require(slot.isAbsolute() && slot.getParent() != null && slot.equals(slot.normalize()) && slot
                        .toString()
                        .chars()
                        .noneMatch(c -> c == ',' || c == '"' || Character.isISOControl(c)), // Docker bind syntax
                "checkpoint slot must be a canonical absolute bind path");
        Path component = slot.getRoot();
        for (Path name : slot) {
            component = component.resolve(name);
            require(stat(component).type() == 0040000, "checkpoint slot path may not contain symlinks");
        }
        var stat = stat(slot);
        int uid = (int) Files.getAttribute(Path.of("/proc/self"), "unix:uid");
        require(stat.mode == 0040700 && stat.uid == uid, "checkpoint slot must be canonical, owned by the bridge and mode 0700");
    }

    static QuotaCheckpoint open(Path slot, UUID task) throws IOException {
        checkSlot(slot);
        var root = slot.resolve("task-" + task);
        var stat = stat(slot);
        var store = new QuotaCheckpoint(root, task, stat.uid, stat.device);
        boolean exists = false;
        try (var entries = Files.newDirectoryStream(slot)) {
            for (Path path : entries) {
                require(path.equals(root), "checkpoint slot is not empty or belongs to another task");
                exists = true;
            }
        }
        if (!exists) {
            mkdir(root);
        }
        store.privateDirectory(root);
        sync(slot);
        return store;
    }

    /**
     * The caller supplies only the last committed seal, or null for a never-started slot.
     */
    Attempt prepare(long generation, @Nullable String priorSeal) throws IOException {
        try {
            Path dir = generationPath(generation);
            privateDirectory(root);
            int count = 0;
            try (var entries = Files.newDirectoryStream(root)) {
                for (Path entry : entries) {
                    require(++count < GENERATION_LIMIT, "checkpoint generation retention limit reached");
                    require(number(entry.getFileName().toString()) < generation, "checkpoint generation must advance");
                    privateDirectory(entry);
                }
            }
            Prior prior = priorSeal == null ? null : decode(priorSeal);
            if (prior == null) {
                require(count == 0, "checkpoint history exists but the committed seal is missing");
            } else {
                require(prior.generation < generation, "checkpoint seal must refer to an earlier generation");
                verify(prior, null);
            }
            mkdir(dir);
            sync(root); // Retain even a partially prepared generation for inspection.
            var next = new Attempt(generation, dir, prior, true);
            mkdir(next.sessions());
            Files.createFile(next.ledger(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.createFile(next.patch(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            if (prior == null) {
                mkdir(next.workspace());
                sync(next.workspace());
            } else {
                verify(prior, dir);
            }
            sync(next.ledger());
            sync(next.patch());
            sync(next.sessions());
            sync(dir);
            return next;
        } catch (IOException e) {
            throw safe(e);
        }
    }

    /**
     * Inspection handle only, not a resumption or seal capability. Paths may be incomplete/untrusted.
     */
    Attempt attempt(long generation) throws IOException {
        privateDirectory(root);
        var dir = generationPath(generation);
        privateDirectory(dir);
        return new Attempt(generation, dir, null, false);
    }

    final class Attempt {
        private final long generation;
        private final Path dir;
        private final @Nullable Prior prior;
        private boolean canSeal;

        private Attempt(long generation, Path dir, @Nullable Prior prior, boolean canSeal) {
            this.generation = generation;
            this.dir = dir;
            this.prior = prior;
            this.canSeal = canSeal;
        }

        Path workspace() {
            return dir.resolve("workspace");
        }

        Path sessions() {
            return dir.resolve("sessions");
        }

        Path ledger() {
            return dir.resolve("ledger");
        }

        Path patch() {
            return dir.resolve("patch");
        }

        /**
         * Host path to the exact copied session, null on a fresh attempt or inspection handle.
         */
        @Nullable Path sessionFile() {
            return prior == null ? null : sessions().resolve(prior.file);
        }

        /**
         * After confirmed container removal and successful Pi close, with trusted typed quota
         * evidence and observed agent_settled (no pending messages, tools or compaction). The saved
         * assistant error is a consistency check, not provider classification or proof of quiescence.
         * The caller independently binds RPC identity and authorization; ledger and patch are not
         * sealed or copied. Validate them separately before reading or using them.
         */
        String seal(String sessionFile, String sessionId) throws IOException {
            try {
                require(canSeal, "checkpoint attempt cannot be sealed");
                require(validIdentity(sessionFile, sessionId), "invalid checkpoint session identity");
                boolean unchanged = prior == null || (prior.file.equals(sessionFile) && prior.id.equals(sessionId));
                require(unchanged, "checkpoint session identity changed");
                privateDirectory(root);
                privateDirectory(dir);
                regular(ledger(), LEDGER_LIMIT);
                regular(patch(), TaskQueue.EXECUTION_PATCH_LIMIT);
                String digest = snapshot(generation, dir, sessionFile, sessionId, null, true);
                sync(dir);
                sync(root);
                canSeal = false;
                return "1:" + generation + ":" + sessionFile + ":" + sessionId + ":" + digest;
            } catch (IOException e) {
                throw safe(e);
            }
        }
    }

    private record Prior(long generation, String file, String id, String digest) {
    }

    private static Prior decode(String seal) throws IOException {
        require(seal.length() <= 425, "invalid checkpoint seal");
        var parts = seal.split(":", -1);
        require(parts.length == 5 && parts[0].equals("1") && validIdentity(parts[2], parts[3]) && DIGEST
                .matcher(parts[4])
                .matches(), "invalid checkpoint seal");
        return new Prior(number(parts[1]), parts[2], parts[3], parts[4]);
    }

    private static boolean validIdentity(String file, String id) {
        return file.length() <= 206 && id.length() <= 128 && SESSION_FILE.matcher(file).matches() && SESSION_ID.matcher(id).matches();
    }

    private static long number(String value) throws IOException {
        if (GENERATION.matcher(value).matches()) {
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException ignored) {
                // Outside the signed generation range.
            }
        }
        throw new Invalid("invalid checkpoint generation");
    }

    private Path generationPath(long generation) throws IOException {
        require(generation > 0, "invalid checkpoint generation");
        return root.resolve(Long.toString(generation));
    }

    private void verify(Prior prior, @Nullable Path destination) throws IOException {
        String digest = snapshot(prior.generation, generationPath(prior.generation), prior.file, prior.id, destination, false);
        require(digest.equals(prior.digest), "checkpoint seal does not match stored data");
    }

    private String snapshot(long generation,
            Path source,
            String file,
            String id,
            @Nullable Path destination,
            boolean flush) throws IOException {
        privateDirectory(source);
        var sessions = source.resolve("sessions");
        privateDirectory(sessions);
        var session = sessions.resolve(file);
        try (var entries = Files.newDirectoryStream(sessions)) {
            for (Path entry : entries) {
                require(entry.equals(session), "checkpoint session directory contains unexpected data");
            }
        }
        Stat info = regular(session, SESSION_LIMIT);
        if (destination == null) {
            validateSession(session, id);
        }
        var digest = sha256();
        try (var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
            out.writeUTF("pi-bridge quota checkpoint v1");
            out.writeUTF(task.toString());
            out.writeLong(generation);
            out.writeUTF(file);
            out.writeUTF(id);
            var tree = new Tree(out, flush);
            tree.file(session, destination == null ? null : destination.resolve("sessions").resolve(file), info);
            if (flush) {
                sync(sessions);
            }
            var workspace = source.resolve("workspace");
            Stat ws = checked(workspace);
            require(ws.type() == 0040000, "checkpoint workspace must be a directory");
            tree.directory(workspace, destination == null ? null : destination.resolve("workspace"), ws, 0);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private final class Tree {
        private final DataOutputStream digest;
        private final boolean flush;
        private final byte[] buffer = new byte[64 * 1024];
        private long bytes;
        private int entries;

        Tree(DataOutputStream digest, boolean flush) {
            this.digest = digest;
            this.flush = flush;
        }

        void directory(Path source, @Nullable Path destination, Stat info, int depth) throws IOException {
            require(depth <= DEPTH_LIMIT && (info.mode & 0500) == 0500, "checkpoint directory limit or mode violation");
            var children = new ArrayList<Path>();
            try (var stream = Files.newDirectoryStream(source)) {
                for (Path path : stream) {
                    require(++entries <= ENTRY_LIMIT, "checkpoint entry limit exceeded");
                    children.add(path);
                }
            }
            children.sort(Comparator.comparing(path -> path.getFileName().toString()));
            digest.writeByte('D');
            digest.writeInt(info.permissions());
            digest.writeInt(children.size());
            if (destination != null) {
                mkdir(destination);
            }
            for (Path child : children) {
                var name = child.getFileName();
                digest.writeUTF(pathText(name));
                var copy = destination == null ? null : destination.resolve(name);
                Stat stat = checked(child);
                switch (stat.type()) {
                    case 0040000 -> directory(child, copy, stat, depth + 1);
                    case 0100000 -> file(child, copy, stat);
                    case 0120000 -> {
                        var target = Files.readSymbolicLink(child);
                        digest.writeByte('L');
                        digest.writeUTF(pathText(target));
                        if (copy != null) {
                            Files.createSymbolicLink(copy, target);
                        }
                    }
                    default -> throw new Invalid("checkpoint workspace contains a special file");
                }
            }
            if (destination != null) {
                chmod(destination, info.permissions());
                sync(destination);
            } else if (flush) {
                sync(source);
            }
        }

        void file(Path source, @Nullable Path destination, Stat stat) throws IOException {
            checkFile(stat, FILE_LIMIT);
            bytes += stat.size;
            require(bytes <= DATA_LIMIT, "checkpoint data limit exceeded");
            digest.writeByte('F');
            digest.writeInt(stat.permissions());
            digest.writeLong(stat.size);
            var permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
            var writeOptions = Set.of(CREATE_NEW, WRITE, NOFOLLOW_LINKS);
            try (var in = FileChannel.open(source, READ, NOFOLLOW_LINKS); // Read our verified source first.
                 var copy = destination == null ? null : FileChannel.open(destination, writeOptions, permissions)) {
                var stream = Channels.newInputStream(in);
                var output = copy == null ? null : Channels.newOutputStream(copy);
                long remaining = stat.size;
                while (remaining > 0) {
                    int n = stream.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                    require(n > 0, "checkpoint file changed while reading");
                    remaining -= n;
                    digest.write(buffer, 0, n);
                    if (output != null) {
                        output.write(buffer, 0, n);
                    }
                }
                require(stream.read() == -1, "checkpoint file changed while reading");
                if (copy != null && destination != null) {
                    chmod(destination, stat.permissions());
                    copy.force(true);
                }
                if (flush) {
                    in.force(true);
                }
            }
        }
    }

    private record Stat(int mode, int uid, long device, int links, long size) {
        int type() {
            return mode & 0170000;
        }

        int permissions() {
            return mode & 0777;
        }
    }

    private static Stat stat(Path path) throws IOException {
        var attrs = Files.readAttributes(path, "unix:mode,uid,dev,nlink,size", NOFOLLOW_LINKS);
        if (attrs.get("mode") instanceof Integer mode && attrs.get("uid") instanceof Integer uid // permissions
                && attrs.get("dev") instanceof Long device && attrs.get("nlink") instanceof Integer links // device and hardlink fence
                && attrs.get("size") instanceof Long size) {
            return new Stat(mode, uid, device, links, size);
        }
        throw new Invalid("checkpoint filesystem lacks Unix file attributes");
    }

    private Stat checked(Path path) throws IOException {
        var stat = stat(path);
        boolean localOwner = stat.uid == uid && stat.device == device;
        require(localOwner && (stat.mode & 07000) == 0, "checkpoint entry has unsupported owner, device or mode");
        return stat;
    }

    private void privateDirectory(Path path) throws IOException {
        require(checked(path).mode == 0040700, "checkpoint directory must be private and not a symlink");
    }

    private Stat regular(Path path, long limit) throws IOException {
        var stat = checked(path);
        checkFile(stat, limit);
        return stat;
    }

    private static void checkFile(Stat stat, long limit) throws IOException {
        boolean regular = stat.type() == 0100000 && stat.links == 1;
        require(regular && (stat.mode & 0400) != 0, "checkpoint file must be readable, regular and have one link");
        require(stat.size <= limit, "checkpoint file size limit exceeded");
    }

    private static void mkdir(Path path) throws IOException {
        Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static void chmod(Path path, int mode) throws IOException {
        Files.setAttribute(path, "unix:mode", mode, NOFOLLOW_LINKS);
    }

    private static void sync(Path path) throws IOException {
        try (var channel = FileChannel.open(path, READ, NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    private static String pathText(Path path) throws IOException {
        String text = path.toString();
        require(path.equals(path.getFileSystem().getPath(text)), "checkpoint path is not representable as text");
        return text;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("missing SHA-256", e);
        }
    }

    private static void require(boolean valid, String message) throws IOException {
        if (!valid) {
            throw new Invalid(message);
        }
    }

    private static final class Invalid extends IOException {
        private static final long serialVersionUID = 1L;

        Invalid(String message) {
            super(message);
        }
    }

    private static IOException safe(IOException e) {
        return e instanceof Invalid ? e : new IOException("checkpoint filesystem I/O failed (check path, permissions and capacity)");
    }

    // Accept the pinned Pi 1.7.0 supervised, linear transcript subset. No extension entries,
    // context edits or branches. Do not project/rewrite the JSONL or invoke Pi on the host.
    private static void validateSession(Path file, String id) throws IOException {
        var line = new ByteArrayOutputStream();
        var seen = new HashSet<String>();
        var pending = new HashSet<String>();
        String previous = null;
        boolean errorTail = false;
        boolean hasUser = false;
        long bytes = 0;
        try (var in = new BufferedInputStream(Files.newInputStream(file, READ, NOFOLLOW_LINKS))) {
            for (int c; (c = in.read()) != -1; ) {
                require(++bytes <= SESSION_LIMIT, "checkpoint session size limit exceeded");
                if (c != '\n') {
                    require(line.size() < RECORD_LIMIT, "checkpoint session record limit exceeded");
                    line.write(c);
                    continue;
                }
                require(line.size() != 0 && seen.size() < ENTRY_LIMIT, "invalid checkpoint session record count");
                var record = JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(line.toByteArray())).toString());
                line.reset();
                require(record != null && record.isObject(), "invalid checkpoint session record");
                Instant.parse(text(record, "timestamp"));
                String type = text(record, "type");
                if (seen.isEmpty()) {
                    var version = record.path("version");
                    boolean expectedVersion = version.isIntegralNumber() && version.canConvertToInt() && version.asInt() == 3;
                    boolean expectedId = id.equals(text(record, "id")) && "/workspace".equals(text(record, "cwd"));
                    require(type.equals("session") && expectedVersion && expectedId && !record.has("parentSession"), "bad session header");
                    seen.add("");
                    continue;
                }
                String entry = text(record, "id");
                var parent = record.path("parentId");
                boolean follows = previous == null ? parent.isNull() : parent.isString() && previous.equals(parent.asString());
                require(ENTRY_ID.matcher(entry).matches() && !seen.contains(entry) && follows, "invalid checkpoint session chain");
                switch (type) {
                    case "message" -> {
                        var message = record.path("message");
                        String role = text(message, "role");
                        var content = message.path("content");
                        errorTail = false;
                        switch (role) {
                            case "user" -> {
                                require(pending.isEmpty() && (content.isString() || content.isArray()), "invalid checkpoint user message");
                                hasUser = true;
                            }
                            case "assistant" -> {
                                String stop = text(message, "stopReason");
                                boolean valid = hasUser && pending.isEmpty() && content.isArray() && STOPS.contains(stop);
                                require(valid, "invalid checkpoint assistant message");
                                for (var block : content) {
                                    if (text(block, "type").equals("toolCall")) {
                                        require(stop.equals("toolUse") && pending.add(text(block, "id")), "invalid checkpoint tool call");
                                    }
                                }
                                require(stop.equals("toolUse") == !pending.isEmpty(), "invalid checkpoint tool boundary");
                                if (stop.equals("error")) {
                                    text(message, "provider");
                                    text(message, "model");
                                    errorTail = !text(message, "errorMessage").isBlank();
                                }
                            }
                            case "toolResult" -> {
                                boolean matches = content.isArray() && pending.remove(text(message, "toolCallId"));
                                require(matches, "unmatched checkpoint tool result");
                            }
                            case "system" -> require(content.isString() && pending.isEmpty(), "invalid checkpoint system message boundary");
                            default -> throw new Invalid("unsupported checkpoint message role");
                        }
                    }
                    case "model_change" -> {
                        text(record, "provider");
                        text(record, "modelId");
                    }
                    case "thinking_level_change" -> text(record, "thinkingLevel");
                    case "compaction" -> {
                        String first = text(record, "firstKeptEntryId");
                        require(pending.isEmpty() && (entry.equals(first) || (!first.isEmpty() && seen.contains(first))) && record
                                .path("summary")
                                .isString() && record.path("tokensBefore").isIntegralNumber(), "invalid checkpoint compaction");
                        errorTail = false;
                    }
                    case "usage" -> {
                        text(record, "kind");
                        text(record, "provider");
                        text(record, "model");
                        require(record.path("usage").isObject(), "invalid checkpoint usage entry");
                    }
                    default -> throw new Invalid("unsupported checkpoint session entry");
                }
                seen.add(entry);
                previous = entry;
            }
        } catch (JacksonException | DateTimeParseException | java.nio.charset.CharacterCodingException e) {
            throw new Invalid("invalid checkpoint JSONL");
        }
        require(line.size() == 0 && errorTail && pending.isEmpty(), "checkpoint session lacks a complete settled assistant error tail");
    }

    private static String text(JsonNode node, String field) throws IOException {
        var value = node.path(field);
        require(value.isString() && !value.asString().isEmpty(), "missing checkpoint session field");
        return value.asString();
    }
}
