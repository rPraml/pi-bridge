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
    private static final long MAX_JS_INTEGER = 9_007_199_254_740_991L;
    private static final List<String> PROVIDER_CODES = List.of("usage_limit_reached", "rate_limit_exceeded", "usage_not_included", // HTTP
            "invalid_api_key", "insufficient_quota", "billing_hard_limit_reached", "model_not_found", "context_length_exceeded");
    private static final List<String> USAGE = List.of("input", "output", "cacheRead", "cacheWrite");
    private static final List<String> COUNTERS = List.of("activeMillis", "requests", "completed", "compactions", "repairs", // counters
            "usageSamples", "costSamples", "input", "output", "cacheRead", "cacheWrite", "quotaRejections");

    enum Stop {
        ACTIVE_TIME, REQUESTS, UNCACHED_TOKENS, CACHED_TOKENS, ESTIMATED_COST, CONTEXT, // resource limits
        FAILED_REPAIRS, REPEATED_REQUEST, REPEATED_TOOL, COMPACTIONS, // watchdogs
        CONCURRENT_REQUEST, UNSUPPORTED_TRANSPORT, CHECKPOINT_STORAGE, CODEX_ACCOUNT_CHANGED, // transport and persistence
        PROBE_TIME, PROBE_OUTPUT, PROBE_INCOMPLETE, UNMETERED_USAGE;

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
        QUOTA_EXHAUSTED, RATE_LIMITED, AMBIGUOUS_RATE_LIMIT, AUTH_OR_ENTITLEMENT, BILLING_CONFIGURATION, PROVIDER_ERROR, INTERRUPTED;

        static @Nullable ProviderFailure read(String value) {
            for (var item : values()) {
                if (item.name().equals(value)) {
                    return item;
                }
            }
            return null;
        }
    }

    record Snapshot(ObjectNode diagnostics, @Nullable Stop stop, @Nullable ProviderFailure providerFailure, @Nullable ObjectNode balance,
                    long retryAtMillis, boolean settledPrimaryQuota, boolean probeSucceeded) {
        boolean confirmedQuota() {
            return providerFailure == ProviderFailure.QUOTA_EXHAUSTED && diagnostics
                    .path("providerStatus")
                    .intValue(0) == 429 && "usage_limit_reached".equals(diagnostics.path("providerCode").stringValue(null));
        }

        boolean advances(@Nullable String previous) {
            if (balance == null || !completeAccounting()) {
                return false;
            }
            if (previous == null) {
                return true;
            }
            var prior = JSON.readTree(previous);
            for (String counter : COUNTERS) {
                if (!"repairs".equals(counter) && balance.path(counter).asLong() < prior.path(counter).asLong()) {
                    return false;
                }
            }
            return balance.path("requests").asLong() > prior.path("requests").asLong() && balance.path("cost").asDouble() >= prior
                    .path("cost")
                    .asDouble();
        }

        boolean knownOrRejected() {
            var observed = diagnostics.path("observed");
            return completeAccounting() && observed.path("usageSamples").longValue(0) + observed
                    .path("quotaRejections")
                    .longValue(0) == observed.path("completed").longValue(-1);
        }

        boolean completeAccounting() {
            var observed = diagnostics.path("observed");
            long requests = observed.path("requests").longValue(0);
            long limit = diagnostics.path("codingLimits").path("requests").longValue(0);
            return requests > 0 && requests <= limit && requests == observed.path("completed").longValue(-1);
        }
    }

    private static Snapshot unknown(ObjectNode diagnostics) {
        return new Snapshot(diagnostics, null, null, null, 0, false, false);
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
                if (field.isMissingNode() && "quotaRejections".equals(name)) {
                    counts.put(name, 0);
                    continue;
                }
                if (!field.isIntegralNumber() || !field.canConvertToLong() || field.longValue() < 0 || field.longValue() > MAX_JS_INTEGER) {
                    return unknown(result);
                }
                counts.put(name, field.longValue());
            }
            long requests = counts.path("requests").longValue();
            long completed = counts.path("completed").longValue();
            long usage = counts.path("usageSamples").longValue();
            long cost = counts.path("costSamples").longValue();
            var usd = value.path("cost");
            if (completed > requests || cost > usage || usage + counts.path("quotaRejections").longValue() > completed || counts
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
            var providerFailure = ProviderFailure.read(value.path("providerFailure").stringValue(""));
            if (providerFailure != null && requests == 0) {
                return unknown(result);
            }
            var balance = counts.deepCopy().put("version", 1).put("cost", usd.doubleValue()).putNull("providerFailure").putNull("stop");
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
            balance.set("warnings", warnings.deepCopy());
            long retryAt = value.path("providerRetryAtMillis").longValue(0);
            if (retryAt < 0 || retryAt > MAX_JS_INTEGER) {
                retryAt = 0;
            }
            boolean primary = "PRIMARY".equals(value.path("providerAttemptKind").stringValue(null));
            int status = value.path("providerStatus").intValue(0);
            if (status >= 100 && status <= 599) {
                result.put("providerStatus", status);
            }
            String code = value.path("providerCode").stringValue("");
            if (PROVIDER_CODES.contains(code)) {
                result.put("providerCode", code);
            }
            if (retryAt > 0) {
                result.put("providerRetryAt", java.time.Instant.ofEpochMilli(retryAt).toString());
            }
            boolean quota = providerFailure == ProviderFailure.QUOTA_EXHAUSTED // code and precedence checked again on the host
                    && status == 429 && primary && "usage_limit_reached".equals(code);
            return new Snapshot(result, stop, providerFailure, balance, retryAt, quota, value.path("probeSucceeded").booleanValue(false));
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
