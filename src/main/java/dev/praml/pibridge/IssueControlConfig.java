package dev.praml.pibridge;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Administrator-controlled opt-in. The issue never selects paths, providers or credentials.
 */
record IssueControlConfig(Duration interval, List<Repository> repositories) {
    record Model(String provider, String id, Set<String> thinking) {
        NativePiRunner.Profile select(String level) {
            if (!thinking.contains(level)) {
                throw new IllegalArgumentException("Thinking level not allowed for this model");
            }
            return new NativePiRunner.Profile(provider, id, level);
        }
    }

    record Repository(Path root, TaskCoordinator.Config coordinator, Set<Long> users, Map<String, Model> models, String defaultModel,
                      IssueAssignment.Options defaults, NativeQuota.@Nullable Policy quota) {
        IssueAssignment.Options select(IssueOptions supplied, IssueAssignment.@Nullable Options previous) {
            var fallback = previous == null ? defaults : previous;
            String level = supplied.thinking() == null ? fallback.profile().thinking() : supplied.thinking();
            var profile = fallback.profile();
            if (previous == null || supplied.model() != null || supplied.thinking() != null) {
                String alias = supplied.model() == null ? defaultModel : supplied.model();
                // A follow-up cannot change a leased profile; thinking-only overrides test against that profile.
                if (previous == null || supplied.model() != null) {
                    profile = model(models, alias).select(level);
                } else if (!profile.thinking().equals(level)) {
                    throw new IllegalArgumentException("Follow-up cannot change the task's thinking level");
                }
            }
            var selected = profile;
            if (models
                    .values()
                    .stream()
                    .noneMatch(model -> model.provider().equals(selected.provider()) && model.id().equals(selected.model()) && model
                            .thinking()
                            .contains(selected.thinking()))) {
                throw new IllegalArgumentException("Task model or thinking level is no longer allowed");
            }
            boolean review = supplied.review() == null ? fallback.review() : supplied.review();
            var budget = supplied.budgetUsd() == null ? fallback.budget() : supplied.budgetUsd();
            if (budget.compareTo(defaults.budget()) > 0) {
                throw new IllegalArgumentException("Budget exceeds the configured USD ceiling");
            }
            var result = new IssueAssignment.Options(profile, review, budget);
            if (previous != null && !previous.equals(result)) {
                throw new IllegalArgumentException("Follow-up cannot change the task's model, review or budget options");
            }
            return result;
        }
    }

    static IssueControlConfig read(Path file) throws IOException {
        var mode = PosixFilePermissions.fromString("rw-------");
        if (!file.isAbsolute() || !file.equals(file.toRealPath()) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !Files
                .getPosixFilePermissions(file)
                .equals(mode)) {
            throw new IOException("Expected a canonical private 0600 issue configuration file");
        }
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = input.readNBytes(65537);
            if (data.length > 65536) {
                throw new IOException("Issue configuration exceeds size limit");
            }
            var parsed = PiRpc.JSON.readTree(data);
            if (parsed == null) {
                throw new IllegalArgumentException("Empty issue configuration");
            }
            return parse(parsed);
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalArgumentException("Malformed issue configuration JSON");
        }
    }

    private static IssueControlConfig parse(JsonNode node) throws IOException {
        keys(node, "acceptNativeIssueExecution", "pollSeconds", "repositories");
        if (!node.path("acceptNativeIssueExecution").booleanValue(false)) {
            throw new IllegalArgumentException("Native issue execution requires explicit local opt-in");
        }
        long seconds = node.path("pollSeconds").longValue(30);
        if ((node.has("pollSeconds") && !node.path("pollSeconds").isIntegralNumber()) || seconds < 15 || seconds > 3600) {
            throw new IllegalArgumentException("pollSeconds must be an integer between 15 and 3600");
        }
        var repositories = node.path("repositories");
        if (!repositories.isArray() || repositories.isEmpty() || repositories.size() > 16) {
            throw new IllegalArgumentException("Configure between 1 and 16 repositories");
        }
        var configured = new ArrayList<Repository>();
        var paths = new HashSet<Path>();
        var ids = new HashSet<Long>();
        var slugs = new HashSet<String>();
        for (var item : repositories) {
            var repo = repository(item);
            var c = repo.coordinator();
            if (!paths.add(repo.root()) || !paths.add(c.clonePath()) || !ids.add(c.repositoryId()) || !slugs.add(c.repository())) {
                throw new IllegalArgumentException("Duplicate repository, clone or state root");
            }
            configured.add(repo);
        }
        return new IssueControlConfig(Duration.ofSeconds(seconds), List.copyOf(configured));
    }

    private static Repository repository(JsonNode node) throws IOException {
        keys(node, "root", "clone", "repository", "repositoryId", "baseBranch", "pi", "agentDir", "users", "models", "defaults", "quota");
        var models = new HashMap<String, Model>();
        var catalog = node.path("models");
        if (!catalog.isObject() || catalog.isEmpty() || catalog.size() > 32) {
            throw new IllegalArgumentException("Expected a bounded nonempty model allowlist");
        }
        for (var entry : catalog.properties()) {
            keys(entry.getValue(), "provider", "id", "thinking");
            String alias = entry.getKey();
            if (!alias.matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,127}")) {
                throw new IllegalArgumentException("Invalid model alias");
            }
            var levels = new HashSet<String>();
            var configured = entry.getValue().path("thinking");
            if (!configured.isArray() || configured.isEmpty() || configured.size() > 7) {
                throw new IllegalArgumentException("Expected a nonempty thinking allowlist");
            }
            var model = new Model(required(entry.getValue(), "provider"), required(entry.getValue(), "id"), levels);
            for (var level : configured) {
                if (!level.isString() || !levels.add(level.stringValue())) {
                    throw new IllegalArgumentException("Invalid thinking allowlist");
                }
                model.select(level.stringValue());
            }
            models.put(alias, new Model(model.provider(), model.id(), Set.copyOf(levels)));
        }
        var defaults = node.path("defaults");
        keys(defaults, "model", "thinking", "review", "budget");
        String alias = required(defaults, "model");
        var profile = model(models, alias).select(required(defaults, "thinking"));
        var budget = defaults.path("budget");
        var review = defaults.path("review");
        if (!budget.isNumber() || !review.isBoolean()) {
            throw new IllegalArgumentException("Expected numeric default budget and boolean default review");
        }
        BigDecimal cap = budget.decimalValue().stripTrailingZeros();
        if (cap.signum() <= 0 || cap.compareTo(BigDecimal.valueOf(10000)) > 0 || cap.scale() > 6) {
            throw new IllegalArgumentException("Invalid default USD budget");
        }
        var users = users(node.path("users"));
        var clone = canonical(node, "clone");
        var pi = canonical(node, "pi");
        var agent = canonical(node, "agentDir");
        String slug = required(node, "repository");
        String branch = required(node, "baseBranch");
        var coordinator = new TaskCoordinator.Config(clone, slug, id(node.path("repositoryId")), branch, pi, agent, profile);
        var options = new IssueAssignment.Options(profile, review.booleanValue(), cap);
        var quota = node.has("quota") ? quota(node.path("quota")) : null;
        return new Repository(canonical(node, "root"), coordinator, users, Map.copyOf(models), alias, options, quota);
    }

    private static NativeQuota.Policy quota(JsonNode node) throws IOException {
        keys(node, "runtime", "accountSha256", "initialSeconds", "maxSeconds", "maxRetries");
        Path runtime = canonical(node, "runtime");
        if (!Files.isRegularFile(runtime) || !runtime.getFileName().toString().endsWith(".mjs")) {
            throw new IllegalArgumentException("Expected a trusted native quota preload file");
        }
        int initial = integer(node, "initialSeconds", 900);
        int maximum = integer(node, "maxSeconds", 14400);
        int retries = integer(node, "maxRetries", 3);
        return new NativeQuota.Policy(runtime, required(node, "accountSha256"), initial, maximum, retries);
    }

    private static int integer(JsonNode node, String key, int fallback) {
        if (!node.has(key)) {
            return fallback;
        }
        var value = node.path(key);
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new IllegalArgumentException("Expected an integer for " + key);
        }
        return value.intValue();
    }

    private static Set<Long> users(JsonNode values) {
        if (!values.isArray() || values.isEmpty() || values.size() > 100) {
            throw new IllegalArgumentException("Expected numeric GitHub user ID allowlist");
        }
        var ids = new HashSet<Long>();
        for (var value : values) {
            if (!ids.add(id(value))) {
                throw new IllegalArgumentException("Duplicate authorized user ID");
            }
        }
        return Set.copyOf(ids);
    }

    private static Model model(Map<String, Model> models, String alias) {
        var model = models.get(alias);
        if (model == null) {
            throw new IllegalArgumentException("Model alias not configured");
        }
        return model;
    }

    private static long id(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0) {
            throw new IllegalArgumentException("Expected a positive numeric GitHub ID");
        }
        return value.longValue();
    }

    private static Path canonical(JsonNode node, String key) throws IOException {
        Path path = Path.of(required(node, key));
        if (!path.isAbsolute()) {
            throw new IllegalArgumentException("Expected absolute path for " + key);
        }
        return path.toRealPath();
    }

    private static String required(JsonNode node, String key) {
        String value = node.path(key).stringValue("");
        if (value.isBlank() || value.length() > 2048) {
            throw new IllegalArgumentException("Missing or invalid " + key);
        }
        return value;
    }

    private static void keys(JsonNode node, String... allowed) {
        if (!node.isObject() || !Set.of(allowed).containsAll(node.propertyNames())) {
            throw new IllegalArgumentException("Unexpected issue configuration keys");
        }
    }
}
