package dev.praml.pibridge;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static dev.praml.pibridge.PiRpc.JSON;
import static dev.praml.pibridge.RpcFailure.Kind.CANCELLED;
import static dev.praml.pibridge.RpcFailure.Kind.PROTOCOL;

/**
 * A single Pi 1.7.0 RPC invocation in a trusted, stopped task's checkout. Not a sandbox.
 */
final class NativePiRunner {
    enum Mode {
        CODING, REVIEW
    }

    /**
     * Values come from a trusted local profile, not directly from an issue.
     */
    record Profile(String provider, String model, String thinking) {
        Profile {
            if (!provider.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}") || !model.matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,127}") || !List
                    .of("off", "minimal", "low", "medium", "high", "xhigh", "max")
                    .contains(thinking)) {
                throw new IllegalArgumentException("Invalid Pi profile");
            }
        }
    }

    enum Outcome {
        COMPLETED, INCOMPLETE, ASSISTANT_FAILED, ABORTED
    }

    /**
     * Usage is cumulative for the session, not a per-attempt delta or billing cap.
     */
    record Result(Outcome outcome, @Nullable Path session, List<String> text, @Nullable ObjectNode usage, boolean settledError) {
    }

    @FunctionalInterface
    interface PromptFence {
        void persist(Path session, long pid) throws IOException;
    }

    private final Path pi;
    private final Path agentDir;
    private final Path sessions;
    private final Duration timeout;

    NativePiRunner(Path pi, Path agentDir, Path sessions, Duration timeout) throws IOException {
        boolean validTimeout = !timeout.isNegative() && !timeout.isZero() && timeout.compareTo(Duration.ofHours(24)) <= 0;
        if (!pi.isAbsolute() || !agentDir.isAbsolute() || !sessions.isAbsolute() || !validTimeout) {
            throw new IllegalArgumentException("Expected absolute paths and a positive timeout of at most 24 hours");
        }
        this.pi = pi.toRealPath();
        this.agentDir = agentDir.toRealPath();
        this.sessions = canonicalDirectory(sessions);
        this.timeout = timeout;
        if (!Files.isRegularFile(this.pi) || !Files.isExecutable(this.pi) || !Files.isDirectory(this.agentDir)) {
            throw new IllegalArgumentException("Expected an executable Pi and an existing agent directory");
        }
        var permissions = Files.getPosixFilePermissions(this.sessions);
        if (!PosixFilePermissions.fromString("rwx------").equals(permissions)) {
            throw new IOException("Expected a private 0700 session root");
        }
    }

    /**
     * Caller holds exclusive task ownership. An existing slot is never implicitly resumed.
     */
    Result run(Path worktree,
            UUID sessionId,
            @Nullable Path resume,
            Profile profile,
            Mode mode,
            String prompt) throws IOException, RpcFailure {
        return run(worktree, sessionId, resume, profile, mode, prompt, false, (file, pid) -> {
        });
    }

    Result run(Path worktree,
            UUID sessionId,
            @Nullable Path resume,
            Profile profile,
            Mode mode,
            String prompt,
            boolean reuseEmptySlot,
            PromptFence fence) throws IOException, RpcFailure {
        return run(worktree, sessionId, resume, profile, mode, prompt, reuseEmptySlot, fence, null);
    }

    Result run(Path worktree,
            UUID sessionId,
            @Nullable Path resume,
            Profile profile,
            Mode mode,
            String prompt,
            boolean reuseEmptySlot,
            PromptFence fence,
            NativeQuota.@Nullable Attempt attempt) throws IOException, RpcFailure {
        if (Thread.currentThread().isInterrupted()) {
            throw new RpcFailure(CANCELLED);
        }
        if (prompt.isBlank() || prompt.length() > 32_000) {
            throw new IllegalArgumentException("Expected a non-empty bounded prompt");
        }
        Path work = canonicalDirectory(worktree);
        String prefix = mode == Mode.CODING ? "coding-" : "review-";
        Path slot = sessions.resolve(prefix + sessionId);
        if (resume == null) {
            if (reuseEmptySlot && Files.exists(slot, LinkOption.NOFOLLOW_LINKS)) {
                canonicalDirectory(slot);
                try (var entries = Files.newDirectoryStream(slot)) {
                    if (entries.iterator().hasNext()) {
                        throw new IOException("Uncheckpointed Pi session slot is not empty");
                    }
                }
            } else {
                Files.createDirectory(slot, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            }
        } else {
            canonicalDirectory(slot);
            validateSession(resume, slot, sessionId, work);
        }
        var argv = new ArrayList<>(List.of(pi.toString(), "--mode", "rpc", "--session-dir", slot.toString()));
        argv.addAll(List.of("--provider", profile.provider(), "--model", profile.model(), "--thinking", profile.thinking()));
        argv.addAll(List.of("--no-extensions", "--no-mcp", "--no-skills", "--no-prompt-templates", "--no-themes"));
        if (mode == Mode.REVIEW) {
            argv.addAll(List.of("--no-tools", "--no-context-files"));
        }
        argv.addAll(resume == null ? List.of("--session-id", sessionId.toString()) : List.of("--session", resume.toString()));
        var builder = new ProcessBuilder(argv).directory(work.toFile());
        builder.environment().put("PI_CODING_AGENT_DIR", agentDir.toString());
        if (attempt != null) {
            attempt.configure(builder.environment());
        }
        try (var rpc = new PiRpc(builder, timeout)) {
            Path file = checkState(rpc.await(rpc.request(PiRpc.Command.STATE, null)), slot, sessionId, resume, profile);
            if (resume == null && Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Fresh Pi session path already exists");
            }
            rpc.await(rpc.request(PiRpc.Command.DISABLE_RETRY, null));
            if (attempt != null) {
                attempt.ready();
            }
            fence.persist(file, rpc.pid());
            if (Thread.currentThread().isInterrupted()) {
                throw new RpcFailure(CANCELLED);
            }
            // Fixed prefix prevents the first line from being interpreted as a Pi slash command.
            var accepted = rpc.await(rpc.request(PiRpc.Command.PROMPT, "Task instructions:\n\n" + prompt));
            if (!"started".equals(accepted.path("disposition").stringValue(null))) {
                throw new RpcFailure(PROTOCOL);
            }
            var settled = rpc.awaitSettlement();
            var usage = usage(rpc.sessionStats(Duration.ofMillis(250)), sessionId, file);
            rpc.finish(Duration.ofSeconds(4));
            Path persisted = null;
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                validateSession(file, slot, sessionId, work);
                persisted = file;
            }
            JsonNode assistant = settled.assistant();
            var outcome = outcome(settled.aborted(), assistant);
            if (outcome == Outcome.COMPLETED && persisted == null) {
                throw new IOException("Pi did not persist its completed session");
            }
            var text = new ArrayList<String>();
            if ((outcome == Outcome.COMPLETED || outcome == Outcome.INCOMPLETE) && assistant != null) {
                for (JsonNode part : assistant.path("text")) {
                    if (part.isString()) {
                        text.add(part.stringValue());
                    }
                }
            }
            boolean settledError = !settled.aborted() && assistant != null && "error".equals(assistant.path("stopReason").stringValue(""));
            return new Result(outcome, persisted, List.copyOf(text), usage, settledError);
        }
    }

    boolean canContinue(Path work, UUID id, Path file) throws IOException {
        return List.of("user", "toolResult", "assistant:toolUse", "assistant:aborted").contains(sessionTail(work, id, file));
    }

    @Nullable String providerCheckpoint(Path work, UUID id, Path file, boolean seal) throws IOException {
        if (!"assistant:error".equals(sessionTail(work, id, file))) {
            return null;
        }
        if (seal) {
            var write = java.nio.file.StandardOpenOption.WRITE;
            var parent = file.getParent();
            try (var channel = FileChannel.open(file, write, LinkOption.NOFOLLOW_LINKS); var directory = FileChannel.open(parent)) {
                channel.force(true);
                directory.force(true);
            }
        }
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    boolean hasCompletedTurn(Path work, UUID id, Path file) throws IOException {
        return "assistant:stop".equals(sessionTail(work, id, file));
    }

    private String sessionTail(Path work, UUID id, Path file) throws IOException {
        validateSession(file, sessions.resolve("coding-" + id), id, work);
        long size = Files.size(file);
        if (size > 32L * 1024 * 1024) {
            throw new IOException("Session exceeds automatic recovery limit");
        }
        try (var channel = java.nio.channels.FileChannel.open(file, LinkOption.NOFOLLOW_LINKS)) {
            var tail = java.nio.ByteBuffer.allocate(1);
            if (size == 0 || channel.read(tail, size - 1) != 1 || tail.get(0) != '\n') {
                return "";
            }
        }
        boolean user = false;
        String last = "";
        try (var input = Files.newBufferedReader(file)) {
            input.readLine(); // Already validated the header and checkout.
            for (String line; (line = input.readLine()) != null; ) {
                var node = JSON.readTree(line);
                if (node == null || !node.isObject() || !node.path("type").isString()) {
                    return "";
                }
                if (!"message".equals(node.path("type").stringValue())) {
                    continue;
                }
                var message = node.path("message");
                String role = message.path("role").stringValue("");
                if ("user".equals(role)) {
                    user = true;
                }
                if (!"system".equals(role)) {
                    last = "assistant".equals(role) ? "assistant:" + message.path("stopReason").stringValue("") : role;
                }
            }
        } catch (tools.jackson.core.JacksonException e) {
            return ""; // No repair or replay of torn or unrecognized history.
        }
        return user ? last : "";
    }

    private static Path checkState(JsonNode state, Path slot, UUID id, @Nullable Path expected, Profile profile) throws RpcFailure {
        String file = state.path("sessionFile").stringValue("");
        var model = state.path("model");
        if (!id.toString().equals(state.path("sessionId").stringValue(null)) || !profile
                .provider()
                .equals(model.path("provider").stringValue(null)) || !profile.model().equals(model.path("id").stringValue(null)) || !profile
                .thinking()
                .equals(state.path("thinkingLevel").stringValue(null)) || state.path("isStreaming").booleanValue(true) || state
                .path("isCompacting")
                .booleanValue(true) || state.path("pendingMessageCount").intValue(-1) != 0) {
            throw new RpcFailure(PROTOCOL);
        }
        try {
            Path path = Path.of(file);
            if (scoped(path, slot) && (expected == null || expected.equals(path))) {
                return path;
            }
        } catch (IllegalArgumentException ignored) {
            // Invalid filesystem data from the child is a protocol failure.
        }
        throw new RpcFailure(PROTOCOL);
    }

    private static @Nullable ObjectNode usage(@Nullable JsonNode stats, UUID id, Path file) {
        if (stats == null || !id.toString().equals(stats.path("sessionId").stringValue(null)) || !file
                .toString()
                .equals(stats.path("sessionFile").stringValue(null))) {
            return null;
        }
        var result = JSON.createObjectNode();
        for (String key : List.of("input", "output", "cacheRead", "cacheWrite", "total")) {
            var value = stats.path("tokens").path(key);
            if (value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0) {
                result.put(key, value.longValue());
            }
        }
        var cost = stats.path("cost");
        if (cost.isNumber() && Double.isFinite(cost.doubleValue()) && cost.doubleValue() >= 0) {
            result.put("estimatedUsd", cost.doubleValue());
        }
        return result.isEmpty() ? null : result;
    }

    private static Outcome outcome(boolean aborted, @Nullable JsonNode assistant) {
        if (aborted) {
            return Outcome.ABORTED;
        }
        return switch (assistant == null ? "" : assistant.path("stopReason").stringValue("")) {
            case "stop" -> Outcome.COMPLETED;
            case "length" -> Outcome.INCOMPLETE;
            case "aborted" -> Outcome.ABORTED;
            default -> Outcome.ASSISTANT_FAILED;
        };
    }

    private static Path canonicalDirectory(Path path) throws IOException {
        if (!path.equals(path.toRealPath()) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected an absolute canonical directory");
        }
        return path;
    }

    private static boolean scoped(Path file, Path slot) {
        return file.isAbsolute() && slot.equals(file.getParent()) && file
                .getFileName()
                .toString()
                .matches("[A-Za-z0-9][A-Za-z0-9._-]{0,199}\\.jsonl");
    }

    private static void validateSession(Path file, Path slot, UUID id, Path work) throws IOException {
        canonicalDirectory(slot);
        if (!scoped(file, slot) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing or invalid Pi session path");
        }
        var header = new ByteArrayOutputStream();
        try (var input = new BufferedInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS))) {
            for (int c; (c = input.read()) != -1 && c != '\n'; ) {
                if (header.size() == 8192) {
                    throw new IOException("Pi session header exceeds limit");
                }
                header.write(c);
            }
        }
        JsonNode node;
        try {
            node = JSON.readTree(header.toByteArray());
        } catch (tools.jackson.core.JacksonException e) {
            throw new IOException("Invalid Pi session header", e);
        }
        if (node == null || !"session".equals(node.path("type").stringValue(null)) || !id
                .toString()
                .equals(node.path("id").stringValue(null)) || !work.toString().equals(node.path("cwd").stringValue(null))) {
            throw new IOException("Pi session identity or checkout mismatch");
        }
    }
}
