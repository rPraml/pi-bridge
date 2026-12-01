package dev.praml.pibridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static dev.praml.pibridge.RpcFailure.Kind.PROTOCOL;
import static dev.praml.pibridge.RpcFailure.Kind.RPC_FRAME_LIMIT;
import static dev.praml.pibridge.RpcFailure.Kind.RPC_PAYLOAD_LIMIT;
import static dev.praml.pibridge.RpcFailure.Kind.RPC_STRUCTURE_LIMIT;

/**
 * Validates one LF-delimited record at a time, retaining only a bounded prefix.
 */
final class RpcFrames extends InputStream {
    private static final int WIRE_LIMIT = 32 * 1024 * 1024;
    private static final JsonMapper SCANNER = JsonMapper
            .builder(JsonFactory
                    .builder()
                    .disable(JsonFactory.Feature.CANONICALIZE_PROPERTY_NAMES)
                    .disable(JsonFactory.Feature.INTERN_PROPERTY_NAMES)
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .disable(StreamReadFeature.AUTO_CLOSE_SOURCE)
                    .streamReadConstraints(StreamReadConstraints
                            .builder()
                            .maxNestingDepth(64)
                            .maxTokenCount(262_144)
                            .maxNameLength(256)
                            .maxStringLength(256)
                            .build())
                    .build())
            .build();

    private final InputStream in;
    private final byte[] chunk = new byte[8192];
    private final byte[] single = new byte[1];
    private final byte[] prefix = new byte[PiRpc.FRAME_LIMIT];
    private int cursor;
    private int available;
    private int size;
    private boolean ended;
    private boolean limit;
    private boolean ioFailure;
    final AtomicLong bytes = new AtomicLong();
    final AtomicLong records = new AtomicLong();
    final AtomicInteger largest = new AtomicInteger();

    RpcFrames(InputStream input) {
        in = input;
    }

    /**
     * Null denotes clean EOF or an advisory record; atEof distinguishes them.
     */
    @Nullable JsonNode next() throws IOException, RpcFailure {
        size = 0;
        ended = false;
        limit = false;
        String type = null;
        boolean assistant = false;
        try (var parser = SCANNER.createParser(new InputStreamReader(this, StandardCharsets.UTF_8.newDecoder()))) {
            var first = parser.nextToken();
            if (first == null && size == 0 && !ended) {
                return null;
            }
            if (first != JsonToken.START_OBJECT) {
                throw new RpcFailure(PROTOCOL);
            }
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                String name = parser.currentName();
                var value = parser.nextToken();
                if ("type".equals(name) && value == JsonToken.VALUE_STRING) {
                    type = parser.getString();
                } else if ("message".equals(name) && (type == null || "message_end".equals(type)) && value == JsonToken.START_OBJECT) {
                    assistant = assistant(parser);
                } else {
                    parser.skipChildren();
                }
            }
            if (parser.currentToken() != JsonToken.END_OBJECT || parser.nextToken() != null || !ended || type == null || type.isEmpty()) {
                throw new RpcFailure(PROTOCOL);
            }
            records.incrementAndGet();
            if ("response".equals(type) || "agent_settled".equals(type) || ("message_end".equals(type) && assistant)) {
                if (size > prefix.length) {
                    throw new RpcFailure(RPC_PAYLOAD_LIMIT);
                }
                return PiRpc.JSON.readTree(prefix, 0, size);
            }
            return "agent_start".equals(type) ? PiRpc.JSON.createObjectNode().put("type", "agent_start") : null;
        } catch (StreamConstraintsException e) {
            throw new RpcFailure(RPC_STRUCTURE_LIMIT);
        } catch (JacksonException e) {
            // JsonParser can wrap malformed UTF-8 and input exceptions. Never log the parser's context.
            if (limit) {
                throw new RpcFailure(RPC_FRAME_LIMIT);
            }
            if (ioFailure) {
                throw new IOException();
            }
            throw new RpcFailure(PROTOCOL);
        } finally {
            bytes.addAndGet((long) size + (ended ? 1 : 0));
            largest.accumulateAndGet(size, Math::max);
        }
    }

    private static boolean assistant(JsonParser parser) {
        boolean found = false;
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
            String name = parser.currentName();
            var value = parser.nextToken();
            if ("role".equals(name) && value == JsonToken.VALUE_STRING) {
                found = "assistant".equals(parser.getString());
            } else {
                parser.skipChildren();
            }
        }
        return found;
    }

    boolean atEof() {
        return !ended && size == 0;
    }

    @Override
    public int read() throws IOException {
        return read(single, 0, 1) == -1 ? -1 : Byte.toUnsignedInt(single[0]);
    }

    @Override
    public int read(byte[] out, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, out.length);
        if (length == 0) {
            return 0;
        }
        if (ended) {
            return -1;
        }
        if (cursor == available) {
            try {
                available = in.read(chunk);
            } catch (IOException e) {
                ioFailure = true;
                throw e;
            }
            cursor = 0;
            if (available == -1) {
                available = 0;
                return -1;
            }
        }
        int end = cursor + Math.min(length, available - cursor);
        int next = cursor;
        while (next < end && chunk[next] != '\n') {
            next++;
        }
        int count = next - cursor;
        int retained = Math.min(count, prefix.length - size);
        if (retained > 0) {
            System.arraycopy(chunk, cursor, prefix, size, retained);
        }
        size += count;
        if (size > WIRE_LIMIT) {
            limit = true;
            throw new IOException();
        }
        System.arraycopy(chunk, cursor, out, offset, count);
        ended = next < end;
        cursor = next + (ended ? 1 : 0);
        return count == 0 ? -1 : count;
    }

    @Override
    public void close() throws IOException {
        in.close();
    }
}
