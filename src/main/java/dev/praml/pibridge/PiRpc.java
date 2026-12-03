package dev.praml.pibridge;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static dev.praml.pibridge.RpcFailure.Kind.BUSY;
import static dev.praml.pibridge.RpcFailure.Kind.CANCELLED;
import static dev.praml.pibridge.RpcFailure.Kind.CLEANUP;
import static dev.praml.pibridge.RpcFailure.Kind.EOF;
import static dev.praml.pibridge.RpcFailure.Kind.EXIT;
import static dev.praml.pibridge.RpcFailure.Kind.IO;
import static dev.praml.pibridge.RpcFailure.Kind.PROTOCOL;
import static dev.praml.pibridge.RpcFailure.Kind.REJECTED;
import static dev.praml.pibridge.RpcFailure.Kind.SHUTDOWN_TIMEOUT;
import static dev.praml.pibridge.RpcFailure.Kind.START;
import static dev.praml.pibridge.RpcFailure.Kind.TIMEOUT;

/**
 * One local RPC session. Only the writer touches stdin; neither output reader calls client code.
 */
final class PiRpc implements AutoCloseable {
    static final int FRAME_LIMIT = 256 * 1024;
    static final JsonMapper JSON = JsonMapper
            .builder(JsonFactory
                    .builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(64).build())
                    .enable(JsonWriteFeature.ESCAPE_NON_ASCII)
                    .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .build();

    private static final int MAX_PENDING = 8;
    private static final byte[] END_OF_INPUT = {};
    private static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(1);

    enum Command {
        STATE("get_state"), PROMPT("prompt"), SESSION_STATS("get_session_stats"), DISABLE_RETRY("set_auto_retry");

        final String wireName;

        Command(String wireName) {
            this.wireName = wireName;
        }
    }

    record Settlement(boolean aborted, @Nullable JsonNode assistant) {
    }

    static final class Ticket {
        private final CompletableFuture<JsonNode> response = new CompletableFuture<>();

        private Ticket() {
        }
    }

    private record Pending(Command command, CompletableFuture<JsonNode> response) {
    }

    private final Process process;
    private final RpcFrames frames;
    private volatile long stderrBytes;
    private final long deadline;
    private final ArrayBlockingQueue<byte[]> writes = new ArrayBlockingQueue<>(MAX_PENDING + 1);
    private final Map<String, Pending> pending = new HashMap<>();
    private final CompletableFuture<Settlement> settled = new CompletableFuture<>();
    private final Set<ProcessHandle> descendants = new LinkedHashSet<>();
    private final Thread reader;
    private final Thread stderr;
    private final Thread writer;
    private long nextId;
    private boolean finishing;
    private @Nullable RpcFailure failure;
    private @Nullable JsonNode lastAssistant;

    PiRpc(ProcessBuilder builder, Duration timeout) throws RpcFailure {
        try {
            process = builder.start();
        } catch (IOException | SecurityException e) {
            throw new RpcFailure(START);
        }
        deadline = System.nanoTime() + timeout.toNanos();
        frames = new RpcFrames(process.getInputStream());
        reader = Thread.ofVirtual().name("pi-stdout").start(this::readStdout);
        stderr = Thread.ofVirtual().name("pi-stderr").start(this::readStderr);
        writer = Thread.ofVirtual().name("pi-stdin").start(this::writeStdin);
    }

    long pid() {
        return process.pid();
    }

    synchronized Ticket request(Command command, @Nullable String message) throws RpcFailure {
        checkFailure();
        if (finishing) {
            throw new RpcFailure(CANCELLED);
        }
        if (pending.size() == MAX_PENDING) {
            throw new RpcFailure(BUSY);
        }
        String id = Long.toString(++nextId);
        var payload = JSON.createObjectNode().put("id", id).put("type", command.wireName);
        if (command == Command.PROMPT) {
            payload.put("message", message);
        } else if (command == Command.DISABLE_RETRY) {
            payload.put("enabled", false);
        }
        byte[] data = JSON.writeValueAsBytes(payload);
        if (data.length > FRAME_LIMIT) {
            throw new RpcFailure(PROTOCOL);
        }
        var ticket = new Ticket();
        pending.put(id, new Pending(command, ticket.response));
        // The lock prevents the reader from handling a response before registration.
        writes.add(data);
        return ticket;
    }

    Settlement awaitSettlement() throws RpcFailure {
        return await(settled);
    }

    JsonNode await(Ticket ticket) throws RpcFailure {
        return await(ticket.response);
    }

    @Nullable JsonNode sessionStats(Duration wait) throws RpcFailure {
        var ticket = request(Command.SESSION_STATS, null);
        long storageGrace = Duration.ofSeconds(4).toNanos();
        long available = Math.max(0, remaining(deadline) - storageGrace);
        try {
            return await(ticket.response, Math.min(wait.toNanos(), available));
        } catch (RpcFailure e) {
            if (e.kind == TIMEOUT || e.kind == REJECTED) {
                return null; // Optional sample. A late reply stays correlated until exit.
            }
            throw e;
        }
    }

    private <T> T await(CompletableFuture<T> answer) throws RpcFailure {
        return await(answer, remaining(deadline));
    }

    private <T> T await(CompletableFuture<T> answer, long waitNanos) throws RpcFailure {
        try {
            T result = answer.get(waitNanos, TimeUnit.NANOSECONDS);
            if (Thread.currentThread().isInterrupted()) {
                throw new RpcFailure(CANCELLED);
            }
            if (remaining(deadline) == 0) {
                throw new RpcFailure(TIMEOUT);
            }
            synchronized (this) {
                checkFailure();
            }
            return result;
        } catch (TimeoutException e) {
            throw new RpcFailure(TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RpcFailure(CANCELLED);
        } catch (ExecutionException e) {
            throw (RpcFailure) e.getCause();
        }
    }

    private void writeStdin() {
        try (var out = process.getOutputStream()) {
            while (true) {
                byte[] data = writes.take();
                // A serialized request is never empty; an empty frame signals shutdown.
                if (data.length == 0) {
                    return;
                }
                out.write(data);
                out.write('\n');
                out.flush();
            }
        } catch (IOException e) {
            fail(IO);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void readStdout() {
        try (frames) {
            while (true) {
                JsonNode record = frames.next();
                if (frames.atEof()) {
                    break;
                }
                if (record != null) {
                    dispatch(record);
                }
            }
            synchronized (this) {
                if (!finishing || hasRequiredReply()) {
                    fail(EOF);
                }
            }
        } catch (RpcFailure e) {
            fail(e.kind);
        } catch (IOException e) {
            fail(IO);
        }
    }

    ObjectNode outputStats() {
        return JSON
                .createObjectNode()
                .put("stdoutBytes", frames.bytes.get())
                .put("stderrBytes", stderrBytes)
                .put("records", frames.records.get())
                .put("largestFrameBytes", frames.largest.get());
    }

    private synchronized void dispatch(JsonNode record) throws RpcFailure {
        String type = record.path("type").stringValue(null);
        if (type == null || type.isEmpty()) {
            throw new RpcFailure(PROTOCOL);
        }
        switch (type) {
            case "response" -> receiveResponse(record);
            case "agent_start" -> lastAssistant = null;
            case "message_end" -> {
                JsonNode message = record.path("message");
                if ("assistant".equals(message.path("role").stringValue(null))) {
                    lastAssistant = message;
                }
            }
            case "agent_settled" -> {
                if (!record.path("aborted").isBoolean()) {
                    throw new RpcFailure(PROTOCOL);
                }
                settled.complete(new Settlement(record.path("aborted").asBoolean(), lastAssistant));
            }
            default -> { /* Do not retain progress, tool records, or extension data. */ }
        }
    }

    private void receiveResponse(JsonNode record) throws RpcFailure {
        String id = record.path("id").stringValue(null);
        Pending call = pending.get(id);
        String command = record.path("command").stringValue(null);
        JsonNode success = record.path("success");
        JsonNode error = record.path("error");
        boolean badStatus = !success.isBoolean() || (!success.asBoolean() && !error.isString());
        if (call == null || !call.command().wireName.equals(command) || badStatus) {
            throw new RpcFailure(PROTOCOL);
        }
        pending.remove(id);
        if (success.asBoolean()) {
            call.response().complete(record.path("data"));
        } else {
            call.response().completeExceptionally(new RpcFailure(REJECTED));
        }
    }

    private void readStderr() {
        try (var in = process.getErrorStream()) {
            byte[] bytes = new byte[8192];
            long total = 0;
            int n;
            while ((n = in.read(bytes)) != -1) {
                total += n;
                stderrBytes = total;
            }
        } catch (IOException e) {
            fail(IO);
        }
    }

    private synchronized void fail(RpcFailure.Kind kind) {
        if (failure == null) {
            var error = new RpcFailure(kind);
            failure = error;
            pending.values().forEach(call -> call.response().completeExceptionally(error));
            pending.clear();
            settled.completeExceptionally(error);
        }
    }

    private boolean awaitStreams(long until) throws InterruptedException {
        if (!reader.join(Duration.ofNanos(remaining(until)))) {
            return false;
        }
        return stderr.join(Duration.ofNanos(remaining(until))) && writer.join(Duration.ofNanos(remaining(until)));
    }

    private void checkFailure() throws RpcFailure {
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * End a successful exchange with stdin EOF, then check exit status and both output streams.
     */
    void finish() throws RpcFailure {
        finish(SHUTDOWN_GRACE);
    }

    private boolean hasRequiredReply() {
        return pending.values().stream().anyMatch(call -> call.command() != Command.SESSION_STATS);
    }

    void finish(Duration grace) throws RpcFailure {
        synchronized (this) {
            checkFailure();
            if (hasRequiredReply() || finishing) {
                throw new RpcFailure(PROTOCOL);
            }
            finishing = true;
            writes.add(END_OF_INPUT);
        }
        process.descendants().forEach(descendants::add);
        long until = System.nanoTime() + Math.min(remaining(deadline), grace.toNanos());
        try {
            boolean exited = process.waitFor(remaining(until), TimeUnit.NANOSECONDS);
            boolean drained = exited && awaitStreams(until);
            synchronized (this) {
                checkFailure();
            }
            if (remaining(deadline) == 0) {
                throw new RpcFailure(TIMEOUT);
            }
            if (!drained) {
                throw new RpcFailure(SHUTDOWN_TIMEOUT);
            }
            if (process.exitValue() != 0) {
                throw new RpcFailure(EXIT);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RpcFailure(CANCELLED);
        }
    }

    private static long remaining(long until) {
        return Math.max(0, until - System.nanoTime());
    }

    @Override
    public void close() throws RpcFailure {
        synchronized (this) {
            finishing = true;
            fail(CANCELLED);
        }
        writer.interrupt();
        ProcessHandle root = process.toHandle();
        process.descendants().forEach(descendants::add);
        // Best effort only. OS isolation is needed to contain detached or racing descendants.
        descendants.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroy);
        root.destroy();
        boolean interrupted = Thread.interrupted();
        try {
            try {
                process.waitFor(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            } finally {
                process.descendants().forEach(descendants::add);
                descendants.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
                root.destroyForcibly();
            }
            long until = System.nanoTime() + SHUTDOWN_GRACE.toNanos();
            boolean drained = false;
            do {
                try {
                    drained = process.waitFor(remaining(until), TimeUnit.NANOSECONDS) && awaitStreams(until);
                    while (remaining(until) > 0 && descendants.stream().anyMatch(ProcessHandle::isAlive)) {
                        TimeUnit.NANOSECONDS.sleep(Math.min(remaining(until), TimeUnit.MILLISECONDS.toNanos(10)));
                    }
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            } while (remaining(until) > 0);
            var survivors = descendants.stream().filter(ProcessHandle::isAlive).map(ProcessHandle::pid).toList();
            if (!drained || !survivors.isEmpty()) {
                throw new RpcFailure(CLEANUP, survivors);
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
