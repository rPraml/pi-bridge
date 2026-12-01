package dev.praml.pibridge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static dev.praml.pibridge.PiRpc.JSON;

/**
 * Trusted configuration and bounded projection of the container's advisory budget ledger.
 */
record CodingBudget(Duration active, Duration verification, ObjectNode limits) {
    private static final List<String> USAGE = List.of("input", "output", "cacheRead", "cacheWrite");
    private static final List<String> COUNTERS = List.of("activeMillis", "requests", "completed", "compactions", "repairs", // counters
            "usageSamples", "costSamples", "input", "output", "cacheRead", "cacheWrite");

    enum Stop {
        ACTIVE_TIME, REQUESTS, UNCACHED_TOKENS, CACHED_TOKENS, ESTIMATED_COST, CONTEXT, // resource limits
        FAILED_REPAIRS, REPEATED_REQUEST, REPEATED_TOOL, COMPACTIONS, // watchdogs
        CONCURRENT_REQUEST, UNSUPPORTED_TRANSPORT;

        static @Nullable Stop read(JsonNode value) {
            for (Stop stop : values()) {
                if (stop.name().equals(value.stringValue(null))) {
                    return stop;
                }
            }
            return null;
        }
    }

    static CodingBudget configure(Map<String, String> env, Duration fallback) {
        String configured = env.getOrDefault("PI_BRIDGE_CODING_BUDGET", "{}");
        var defaults = JSON
                .createObjectNode()
                .put("activeSeconds", fallback.toSeconds())
                .put("requests", 200)
                .put("uncachedTokens", 1_500_000)
                .put("cachedTokens", 25_000_000)
                .put("cost", 50.0)
                .put("contextReserve", 16_384)
                .put("repairs", 10)
                .put("repeats", 8)
                .put("compactions", 8);
        try {
            var overrides = configured.length() <= 2048 ? JSON.readTree(configured) : null;
            if (overrides == null || !overrides.isObject()) {
                throw invalid();
            }
            for (var entry : overrides.properties()) {
                String key = entry.getKey();
                var value = entry.getValue();
                long max = switch (key) {
                    case "activeSeconds" -> 7200;
                    case "requests", "compactions" -> 5000;
                    case "repeats" -> 64;
                    case "repairs" -> 128;
                    case "contextReserve" -> 100_000;
                    case "uncachedTokens", "cachedTokens" -> 1_000_000_000;
                    default -> 0;
                };
                if ("cost".equals(key) && value.isNumber() && value.doubleValue() > 0 && value.doubleValue() <= 10_000) {
                    defaults.put(key, value.doubleValue());
                } else if (value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0 && value.longValue() <= max) {
                    defaults.put(key, value.longValue());
                } else {
                    throw invalid();
                }
            }
        } catch (JacksonException e) {
            throw invalid();
        }
        var active = Duration.ofSeconds(defaults.remove("activeSeconds").longValue());
        String verification = env.get("PI_BRIDGE_VERIFICATION_SECONDS");
        var testTimeout = verification == null ? fallback : DockerWorker.githubTimeout(verification);
        return new CodingBudget(active, testTimeout, defaults.put("activeMillis", active.toMillis()));
    }

    private static DockerWorker.InvalidOptions invalid() {
        return new DockerWorker.InvalidOptions("invalid PI_BRIDGE_CODING_BUDGET (expected bounded positive numeric limits)");
    }

    enum ProviderFailure {
        QUOTA_EXHAUSTED, RATE_LIMITED
    }

    record Snapshot(ObjectNode diagnostics, @Nullable Stop stop, @Nullable ProviderFailure providerFailure) {
        boolean completeAccounting() {
            var observed = diagnostics.path("observed");
            long requests = observed.path("requests").longValue(0);
            long limit = diagnostics.path("codingLimits").path("requests").longValue(0);
            return requests > 0 && requests <= limit && requests == observed.path("completed").longValue(-1);
        }
    }

    private static Snapshot unknown(ObjectNode diagnostics) {
        return new Snapshot(diagnostics, null, null);
    }

    Snapshot read(Path ledger, long codingStageMillis, long elapsedMillis) {
        var result = JSON
                .createObjectNode()
                .put("codingStageMillis", codingStageMillis)
                .put("verificationLimitMillis", verification.toMillis())
                .put("quotaWaitMillis", 0)
                .put("elapsedMillis", elapsedMillis)
                .put("requestConfidence", "unknown")
                .put("tokenConfidence", "unknown")
                .put("costConfidence", "unknown");
        result.set("codingLimits", limits);
        try (var in = Files.newInputStream(ledger)) {
            byte[] data = in.readNBytes(4097);
            if (data.length == 0 || data.length > 4096) {
                return unknown(result);
            }
            var value = JSON.readTree(data);
            if (value == null || value.path("version").intValue(-1) != 1) {
                return unknown(result);
            }
            var counts = JSON.createObjectNode();
            for (var name : COUNTERS) {
                var field = value.path(name);
                if (!field.isIntegralNumber() || !field.canConvertToLong() || field.longValue() < 0) {
                    return unknown(result);
                }
                counts.put(name, field.longValue());
            }
            long requests = counts.path("requests").longValue();
            long completed = counts.path("completed").longValue();
            long usage = counts.path("usageSamples").longValue();
            long cost = counts.path("costSamples").longValue();
            var usd = value.path("cost");
            if (completed > requests || usage > completed || cost > completed || counts
                    .path("compactions")
                    .longValue() > requests || !nonNegative(usd)) {
                return unknown(result);
            }
            var termination = value.path("stop");
            var stop = Stop.read(termination.path("reason"));
            var stopObserved = termination.path("observed");
            var stopLimit = termination.path("limit");
            if (!termination.isNull() && (stop == null || !nonNegative(stopObserved) || !nonNegative(stopLimit))) {
                return unknown(result);
            }
            var providerFailure = switch (value.path("providerFailure").stringValue("")) {
                case "QUOTA_EXHAUSTED" -> ProviderFailure.QUOTA_EXHAUSTED;
                case "RATE_LIMITED" -> ProviderFailure.RATE_LIMITED;
                default -> null;
            };
            if (providerFailure != null && requests == 0) {
                return unknown(result);
            }
            if (usage == 0) {
                counts.remove(USAGE);
            }
            if (cost != 0) {
                counts.put("estimatedCost", usd.doubleValue());
            }
            result.set("observed", counts);
            result
                    .put("requestConfidence", "reserved")
                    .put("tokenConfidence", confidence(usage, requests))
                    .put("costConfidence", confidence(cost, requests));
            var warnings = result.putArray("warnings");
            for (var item : value.path("warnings")) {
                var warning = Stop.read(item);
                if (warning != null && warnings.size() < Stop.values().length) {
                    warnings.add(warning.name());
                }
            }
            if (stop != null) {
                result
                        .putObject("stop")
                        .put("reason", stop.name())
                        .put("observed", stopObserved.doubleValue())
                        .put("limit", stopLimit.doubleValue());
            }
            if (providerFailure != null) {
                result.put("providerFailure", providerFailure.name());
            }
            return new Snapshot(result, stop, providerFailure);
        } catch (IOException | JacksonException e) {
            return unknown(result);
        }
    }

    private static boolean nonNegative(JsonNode value) {
        return value.isNumber() && Double.isFinite(value.doubleValue()) && value.doubleValue() >= 0;
    }

    private static String confidence(long samples, long requests) {
        return samples == 0 ? "unknown" : samples == requests ? "observed" : "partial";
    }
}
