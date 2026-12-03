package dev.praml.pibridge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import java.util.function.DoubleSupplier;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Verified evidence from the pinned transport, never an interpretation of assistant or tool text.
 */
final class NativeQuota {
    enum Reason {
        QUOTA_EXHAUSTED, RATE_LIMITED, TEMPORARY_PROVIDER
    }

    record Policy(Path runtime, String account, int initialSeconds, int maxSeconds, int maxRetries) {
        Policy {
            boolean interval = initialSeconds >= 15 && maxSeconds >= initialSeconds && maxSeconds <= 86400;
            if (!runtime.isAbsolute() || !account.matches("[a-f0-9]{64}") || !interval || maxRetries < 1 || maxRetries > 8) {
                throw new IllegalArgumentException("Invalid native quota policy");
            }
        }

        boolean supports(NativePiRunner.Profile profile) {
            return "openai-codex".equals(profile.provider());
        }

        String binding() throws IOException {
            try (var input = Files.newInputStream(runtime, LinkOption.NOFOLLOW_LINKS)) {
                byte[] script = input.readNBytes(65537);
                if (script.length == 0 || script.length > 65536) {
                    throw new IOException("Invalid native quota preload size");
                }
                var hash = java.security.MessageDigest.getInstance("SHA-256").digest(script);
                return runtime + ":" + java.util.HexFormat
                        .of()
                        .formatHex(hash) + ":" + initialSeconds + ":" + maxSeconds + ":" + maxRetries;
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new AssertionError(e);
            }
        }
    }

    record Signal(Reason reason, long providerRetryAt, String ledger) {
    }

    record Wait(String account, String binding, Reason reason, long due, int retries, String ledger, @Nullable String transcript) {
        Wait reserve() {
            return new Wait(account, binding, reason, due, retries + 1, ledger, transcript);
        }
    }

    static Wait schedule(Policy policy,
            String binding,
            Signal signal,
            int retries,
            Clock clock,
            DoubleSupplier jitter,
            @Nullable String transcript) {
        long base = Math.min(policy.maxSeconds(), (long) policy.initialSeconds() << retries) * 1000;
        long delay = Math.min(policy.maxSeconds() * 1000L, base + (long) (base * jitter.getAsDouble() / 2));
        long due = Math.max(clock.millis() + delay, signal.providerRetryAt());
        return new Wait(policy.account(), binding, signal.reason(), due, retries, signal.ledger(), transcript);
    }

    static final class Attempt implements AutoCloseable {
        private final Path file;
        private final Policy policy;
        private final @Nullable Wait previous;
        private final String nonce = UUID.randomUUID().toString();

        Attempt(Path root, Policy policy, @Nullable Wait previous) throws IOException {
            var mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
            file = Files.createTempFile(root, "native-quota-", ".json", mode);
            this.policy = policy;
            this.previous = previous;
        }

        void configure(Map<String, String> env) {
            env.put("NODE_OPTIONS", "--import=" + policy.runtime().toUri().toASCIIString());
            env.put("PI_BRIDGE_NATIVE_LEDGER", file.toString());
            env.put("PI_BRIDGE_NATIVE_ATTEMPT", nonce);
            env.put("PI_BRIDGE_NATIVE_ACCOUNT", policy.account());
            env.remove("PI_BRIDGE_NATIVE_PREVIOUS");
            if (previous != null) {
                env.put("PI_BRIDGE_NATIVE_PREVIOUS", previous.ledger());
            }
        }

        void ready() throws IOException {
            var value = read();
            if (value == null || !value.path("requests").isIntegralNumber() || !value.path("stop").isNull() || !value
                    .path("providerFailure")
                    .isNull()) {
                throw new IOException("Pi did not start the reviewed native quota adapter");
            }
        }

        @Nullable Signal signal() throws IOException {
            var value = read();
            if (value == null || !value.path("stop").isNull() || !"PRIMARY".equals(value.path("providerAttemptKind").stringValue(""))) {
                return null;
            }
            int requests = value.path("requests").intValue(-1);
            if (requests <= 0 || requests > 128 || requests != value.path("completed").intValue(-1)) {
                return null;
            }
            String failure = value.path("providerFailure").stringValue("");
            Reason reason = switch (failure) {
                case "QUOTA_EXHAUSTED" -> Reason.QUOTA_EXHAUSTED;
                case "RATE_LIMITED" -> Reason.RATE_LIMITED;
                case "TEMPORARY_PROVIDER" -> Reason.TEMPORARY_PROVIDER;
                default -> null;
            };
            if (reason == null) {
                return null;
            }
            var retry = value.path("providerRetryAtMillis");
            long at = retry.isIntegralNumber() && retry.canConvertToLong() ? retry.longValue() : 0;
            if (at < 0 || at > 9_007_199_254_740_991L) {
                return null;
            }
            return new Signal(reason, at, PiRpc.JSON.writeValueAsString(value));
        }

        private @Nullable JsonNode read() throws IOException {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(4097);
                if (bytes.length == 0 || bytes.length > 4096) {
                    return null;
                }
                var data = PiRpc.JSON.readTree(bytes);
                return data != null && data.path("version").intValue() == 1 && nonce.equals(data
                        .path("attempt")
                        .stringValue("")) ? data : null;
            } catch (tools.jackson.core.JacksonException e) {
                return null;
            }
        }

        @Override
        public void close() throws IOException {
            Files.deleteIfExists(file);
        }
    }

    private NativeQuota() {
    }
}
