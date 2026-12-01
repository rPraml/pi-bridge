package dev.praml.pibridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Writer;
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
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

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
                            .maxStringLength(WIRE_LIMIT)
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
        Assistant assistant = null;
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
                    type = smallString(parser);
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
            if ("message_end".equals(type) && assistant != null) {
                if (assistant.problem() != null) {
                    throw new RpcFailure(assistant.problem());
                }
                return PiRpc.JSON.createObjectNode().put("type", "message_end").set("message", assistant.message());
            }
            if ("response".equals(type) || "agent_settled".equals(type)) {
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

    private record Assistant(ObjectNode message, RpcFailure.@Nullable Kind problem) {
    }

    private static @Nullable Assistant assistant(JsonParser parser) throws RpcFailure {
        String role = null;
        String reason = null;
        var texts = PiRpc.JSON.createArrayNode();
        RpcFailure.Kind problem = PROTOCOL; // A successful message needs a content array.
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
            String name = parser.currentName();
            var value = parser.nextToken();
            if ("role".equals(name) && value == JsonToken.VALUE_STRING) {
                role = smallString(parser);
            } else if ("stopReason".equals(name) && value == JsonToken.VALUE_STRING) {
                reason = smallString(parser);
            } else if ("content".equals(name) && value == JsonToken.START_ARRAY && mayHaveFinalText(role, reason)) {
                problem = textContent(parser, texts);
            } else {
                parser.skipChildren();
            }
        }
        if (!"assistant".equals(role)) {
            return null;
        }
        var message = PiRpc.JSON.createObjectNode().put("role", "assistant");
        if (reason != null) {
            message.put("stopReason", reason);
        }
        // Interim tool-call and failed messages need only the stop reason, not their payload.
        boolean complete = "stop".equals(reason) || "length".equals(reason);
        if (complete) {
            message.set("text", texts);
        }
        return new Assistant(message, complete ? problem : null);
    }

    private static boolean mayHaveFinalText(@Nullable String role, @Nullable String reason) {
        return (role == null || "assistant".equals(role)) && (reason == null || "stop".equals(reason) || "length".equals(reason));
    }

    private static RpcFailure.@Nullable Kind textContent(JsonParser parser, ArrayNode texts) throws RpcFailure {
        int remaining = PiRpc.FRAME_LIMIT - 2; // The projected JSON array brackets.
        RpcFailure.Kind problem = null;
        var text = new BoundedText();
        JsonToken token;
        while ((token = parser.nextToken()) != null && token != JsonToken.END_ARRAY) {
            if (token != JsonToken.START_OBJECT || problem != null) {
                parser.skipChildren();
                continue;
            }
            String type = null;
            boolean hasText = false;
            text.reset(remaining - 3); // Quotes and separator, including empty blocks.
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                String name = parser.currentName();
                var value = parser.nextToken();
                if ("type".equals(name) && value == JsonToken.VALUE_STRING) {
                    type = smallString(parser);
                } else if ("text".equals(name) && value == JsonToken.VALUE_STRING && (type == null || "text".equals(type))) {
                    hasText = true;
                    parser.readString(text);
                } else {
                    parser.skipChildren();
                }
            }
            if ("text".equals(type)) {
                if (!hasText) {
                    problem = PROTOCOL;
                } else if (text.remaining < 0) {
                    problem = RPC_PAYLOAD_LIMIT;
                } else {
                    remaining = text.remaining;
                    texts.add(text.value.toString());
                }
            }
        }
        return token == null ? PROTOCOL : problem;
    }

    private static String smallString(JsonParser parser) throws RpcFailure {
        var text = new BoundedText();
        text.reset(256);
        parser.readString(text);
        if (text.remaining < 0) {
            throw new RpcFailure(RPC_STRUCTURE_LIMIT);
        }
        return text.value.toString();
    }

    /**
     * Counts ASCII JSON-escaped bytes and never grows with discarded characters.
     */
    private static final class BoundedText extends Writer {
        private final StringBuilder value = new StringBuilder();
        private int remaining;

        void reset(int budget) {
            value.setLength(0);
            remaining = budget;
        }

        @Override
        public void write(char[] chars, int offset, int length) {
            int end = offset + length;
            int next = offset;
            while (next < end && remaining >= 0) {
                char c = chars[next++];
                remaining -= switch (c) {
                    case '"', '\\', '\b', '\f', '\n', '\r', '\t' -> 2;
                    default -> c < 32 || c > 127 ? 6 : 1;
                };
            }
            if (remaining >= 0) {
                value.append(chars, offset, length);
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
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
