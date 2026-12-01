package dev.praml.pibridge;

import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.convert.DurationStyle;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

record GithubConfig(Set<String> excludedUsers, Map<String, Section> sections, boolean riskAccepted, @Nullable Dispatch dispatch,
                    boolean quotaAvailability, boolean quotaContinuationFallback) {
    private static final int MAX_BYTES = 64 * 1024;
    private static final int MAX_DEPTH = 8;
    private static final Duration MAX_DURATION = Duration.ofHours(1);
    private static final Pattern REPOSITORY = Pattern.compile("[a-z0-9][a-z0-9-]*/[a-z0-9_.-]+");
    private static final Pattern TEAM = Pattern.compile("[a-z0-9][a-z0-9-]*/[a-z0-9][a-z0-9_-]*");
    private static final Pattern USER = Pattern.compile("[a-z0-9][a-z0-9_-]*(?:\\[bot\\])?");

    GithubConfig {
        excludedUsers = Set.copyOf(excludedUsers);
        sections = Map.copyOf(sections);
    }

    GithubConfig(Set<String> excludedUsers, Map<String, Section> sections) {
        this(excludedUsers, sections, false, null, false, false);
    }

    record Dispatch(String image, String model, List<String> verification, @Nullable String seconds) {
    }

    record Snapshot(GithubConfig config, String fingerprint) {
    }

    record Section(List<String> repositories, Set<String> users, Set<String> teams, Duration pollInterval, Duration debounce,
                   Map<String, String> automaticBases) {
        Section {
            repositories = List.copyOf(repositories);
            users = Set.copyOf(users);
            teams = Set.copyOf(teams);
            automaticBases = Map.copyOf(automaticBases);
        }

        Section(List<String> repositories, Set<String> users, Set<String> teams, Duration pollInterval, Duration debounce) {
            this(repositories, users, teams, pollInterval, debounce, Map.of());
        }
    }

    static GithubConfig load(Path file) throws IOException {
        try (var input = Files.newInputStream(file)) {
            return parse(input.readNBytes(MAX_BYTES + 1)).config();
        }
    }

    static Snapshot trusted(Path file) throws IOException {
        if (!file.isAbsolute() || !file.equals(file.normalize()) || file.getParent() == null) {
            throw invalid("automatic dispatch requires an absolute, normalized configuration path");
        }
        Object self = Files.getAttribute(Path.of("/proc/self"), "unix:uid");
        // Walk from root so no untrusted directory can substitute the next path component.
        Path entry = file.getRoot();
        for (Path name : file) {
            entry = entry.resolve(name);
            var attributes = Files.readAttributes(entry, "unix:mode,uid,nlink", LinkOption.NOFOLLOW_LINKS);
            if (!(attributes.get("mode") instanceof Integer mode)) {
                throw invalid("cannot verify automatic dispatch configuration permissions");
            }
            Object uid = attributes.get("uid");
            boolean root = Integer.valueOf(0).equals(uid);
            boolean leaf = entry.equals(file);
            boolean writable = (mode & 0022) != 0;
            if (!(root || self.equals(uid)) || (mode & 0170000) != (leaf ? 0100000 : 0040000) || (leaf && !Integer
                    .valueOf(1)
                    .equals(attributes.get("nlink"))) || (writable && (leaf || !root || (mode & 01000) == 0))) {
                throw invalid("automatic dispatch configuration and its parents must be administrator-controlled (see GITHUB.md)");
            }
        }
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            return parse(input.readNBytes(MAX_BYTES + 1));
        }
    }

    private static Snapshot parse(byte[] bytes) {
        if (bytes.length > MAX_BYTES) {
            throw invalid("file exceeds 64 KiB");
        }
        var options = new LoaderOptions();
        options.setNestingDepthLimit(MAX_DEPTH);
        options.setCodePointLimit(MAX_BYTES);
        options.setMaxAliasesForCollections(0);
        // Compose only: never construct YAML-specified Java objects or flatten merge keys.
        options.setMergeOnCompose(false);
        Node root;
        String yaml;
        try {
            yaml = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            root = new Yaml(options).compose(new StringReader(yaml));
        } catch (CharacterCodingException | YAMLException e) {
            // Parser diagnostics may contain raw YAML snippets; do not attach the cause.
            throw invalid("expected one valid UTF-8 YAML document within parser limits");
        }
        var top = fields(root, "document", "exclude-users", "github", // intake
                "automatic-dispatch", "automatic-dispatch-risk-acceptance", "quota-availability", "quota-continuation-fallback");
        Set<String> excludedUsers = Set.copyOf(optionalList(top, "exclude-users", USER));
        var sections = new LinkedHashMap<String, Section>();
        var seenRepositories = new HashSet<String>();
        mapping(top.get("github"), "github").forEach((name, node) -> sections.put(name, section(node, seenRepositories)));
        String riskKey = "automatic-dispatch-risk-acceptance";
        var risk = top.get(riskKey);
        String acceptance = risk == null ? "disabled" : scalar(risk, riskKey, Tag.STR);
        if (!Set.of("disabled", "owner-approved").contains(acceptance)) {
            throw invalid("automatic-dispatch-risk-acceptance must be disabled or owner-approved");
        }
        var dispatch = top.containsKey("automatic-dispatch") ? dispatch(top.get("automatic-dispatch")) : null;
        boolean availability = optIn(top, "quota-availability", "owner-enabled");
        boolean fallback = optIn(top, "quota-continuation-fallback", "owner-approved");
        var config = new GithubConfig(excludedUsers, sections, acceptance.equals("owner-approved"), dispatch, availability, fallback);
        return new Snapshot(config, GithubStore.hash(yaml));
    }

    private static boolean optIn(Map<String, Node> fields, String key, String enabled) {
        var node = fields.get(key);
        String value = node == null ? "disabled" : scalar(node, key, Tag.STR);
        if (!"disabled".equals(value) && !enabled.equals(value)) {
            throw invalid(key + " must be disabled or " + enabled);
        }
        return enabled.equals(value);
    }

    private static Dispatch dispatch(@Nullable Node node) {
        var settings = fields(node, "automatic-dispatch", "image", "model", "verification-argv", "timeout-seconds");
        if (!(settings.get("verification-argv") instanceof SequenceNode sequence) || !plain(sequence, Tag.SEQ)) {
            throw invalid("verification-argv must be a list of strings");
        }
        var argv = sequence.getValue().stream().map(arg -> scalar(arg, "verification-argv", Tag.STR)).toList();
        var timeout = settings.get("timeout-seconds");
        String seconds = timeout == null ? null : scalar(timeout, "timeout-seconds", Tag.INT);
        DockerWorker.githubTimeout(seconds);
        String image = scalar(settings.get("image"), "image", Tag.STR);
        String model = scalar(settings.get("model"), "model", Tag.STR);
        return new Dispatch(image, model, GithubDispatch.testArguments(PiRpc.JSON.writeValueAsString(argv)), seconds);
    }

    private static Section section(Node node, Set<String> seenRepositories) {
        var fields = fields(node, "github section", "repositories", "authorization", "poll-interval", "debounce", "automatic-dispatch");
        var repositories = slugList(fields.get("repositories"), "repositories", REPOSITORY);
        if (repositories.isEmpty()) {
            throw invalid("repositories must not be empty");
        }
        for (String slug : repositories) {
            if (slug.endsWith("/.") || slug.endsWith("/..")) {
                throw invalid("invalid repository slug");
            }
            // Stable repository IDs (e.g. renamed repositories) are checked by the caller.
            if (!seenRepositories.add(slug)) {
                throw invalid("duplicate repository slug");
            }
        }
        var authorization = fields(fields.get("authorization"), "authorization", "users", "teams");
        var users = Set.copyOf(optionalList(authorization, "users", USER));
        var teams = Set.copyOf(optionalList(authorization, "teams", TEAM));
        if (users.isEmpty() && teams.isEmpty()) {
            throw invalid("authorization must specify at least one user or team");
        }
        var poll = duration(fields, "poll-interval", Duration.ofSeconds(15), false);
        var debounce = duration(fields, "debounce", Duration.ofSeconds(60), true);
        var bases = new LinkedHashMap<String, String>();
        if (fields.containsKey("automatic-dispatch")) {
            mapping(fields.get("automatic-dispatch"), "repository automatic-dispatch").forEach((key, value) -> {
                String slug = key.toLowerCase(Locale.ROOT);
                String sha = scalar(value, "reviewed base commit", Tag.STR);
                if (!StandardCharsets.US_ASCII.newEncoder().canEncode(key) || !repositories.contains(slug) || !GithubGit.SHA
                        .matcher(sha)
                        .matches() || bases.putIfAbsent(slug, sha) != null) {
                    throw invalid("automatic-dispatch requires unique in-section repositories with full reviewed base SHAs");
                }
            });
        }
        return new Section(repositories, users, teams, poll, debounce, bases);
    }

    private static Duration duration(Map<String, Node> fields, String field, Duration fallback, boolean allowZero) {
        if (!fields.containsKey(field)) {
            return fallback;
        }
        String value = scalar(fields.get(field), field, Tag.STR, Tag.INT);
        Duration duration;
        try {
            duration = DurationStyle.detectAndParse(value);
        } catch (IllegalArgumentException e) {
            throw invalid("invalid " + field + " duration");
        }
        if (duration.isNegative() || (!allowZero && duration.isZero()) || duration.compareTo(MAX_DURATION) > 0) {
            throw invalid(field + " duration is out of range");
        }
        return duration;
    }

    private static List<String> optionalList(Map<String, Node> fields, String field, Pattern pattern) {
        return fields.containsKey(field) ? slugList(fields.get(field), field, pattern) : List.of();
    }

    private static List<String> slugList(@Nullable Node node, String field, Pattern pattern) {
        if (!(node instanceof SequenceNode sequence) || !plain(sequence, Tag.SEQ)) {
            throw invalid(field + " must be a list");
        }
        var values = new ArrayList<String>();
        for (Node entry : sequence.getValue()) {
            String value = scalar(entry, field, Tag.STR);
            // Match ASCII GitHub identifiers, not Unicode characters that lowercase to ASCII.
            String folded = value.toLowerCase(Locale.ROOT);
            if (!StandardCharsets.US_ASCII.newEncoder().canEncode(value) || !pattern.matcher(folded).matches()) {
                throw invalid("invalid entry in " + field);
            }
            values.add(folded);
        }
        return values;
    }

    private static Map<String, Node> fields(@Nullable Node node, String field, String... allowed) {
        var map = mapping(node, field);
        if (!Set.of(allowed).containsAll(map.keySet())) {
            throw invalid("unknown field in " + field);
        }
        return map;
    }

    private static Map<String, Node> mapping(@Nullable Node node, String field) {
        if (!(node instanceof MappingNode mapping) || !plain(mapping, Tag.MAP)) {
            throw invalid(field + " must be a mapping");
        }
        var values = new LinkedHashMap<String, Node>();
        for (var entry : mapping.getValue()) {
            String key = scalar(entry.getKeyNode(), field + " key", Tag.STR);
            if (values.putIfAbsent(key, entry.getValueNode()) != null) {
                throw invalid("duplicate key in " + field);
            }
        }
        return values;
    }

    private static String scalar(@Nullable Node node, String field, Tag... tags) {
        if (node instanceof ScalarNode scalar && !scalar.getValue().isBlank()) {
            for (Tag tag : tags) {
                if (plain(scalar, tag)) {
                    return scalar.getValue();
                }
            }
        }
        throw invalid("invalid scalar for " + field);
    }

    private static boolean plain(Node node, Tag tag) {
        // Scalar aliases also resolve to anchored nodes; reject anchors on every accepted node.
        return node.getAnchor() == null && tag.equals(node.getTag());
    }

    private static IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException("Invalid GitHub configuration: " + reason);
    }
}
