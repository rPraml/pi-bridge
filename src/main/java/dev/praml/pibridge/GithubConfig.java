package dev.praml.pibridge;

import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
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

record GithubConfig(long appId, Path privateKey, Set<String> excludedUsers, Map<String, Section> sections) {
    private static final int MAX_BYTES = 64 * 1024;
    private static final int MAX_DEPTH = 8;
    private static final Duration MAX_DURATION = Duration.ofHours(1);
    private static final Pattern APP_ID = Pattern.compile("[1-9][0-9]*");
    private static final Pattern REPOSITORY = Pattern.compile("[a-z0-9][a-z0-9-]*/[a-z0-9_.-]+");
    private static final Pattern TEAM = Pattern.compile("[a-z0-9][a-z0-9-]*/[a-z0-9][a-z0-9_-]*");
    private static final Pattern USER = Pattern.compile("[a-z0-9][a-z0-9_-]*(?:\\[bot\\])?");

    GithubConfig {
        excludedUsers = Set.copyOf(excludedUsers);
        sections = Map.copyOf(sections);
    }

    record Section(List<String> repositories, Set<String> users, Set<String> teams, Duration pollInterval, Duration debounce) {
        Section {
            repositories = List.copyOf(repositories);
            users = Set.copyOf(users);
            teams = Set.copyOf(teams);
        }
    }

    static GithubConfig load(Path file) throws IOException {
        byte[] bytes;
        try (var input = Files.newInputStream(file)) {
            bytes = input.readNBytes(MAX_BYTES + 1);
        }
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
        try {
            String yaml = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            root = new Yaml(options).compose(new StringReader(yaml));
        } catch (CharacterCodingException | YAMLException e) {
            // Parser diagnostics may contain raw YAML snippets; do not attach the cause.
            throw invalid("expected one valid UTF-8 YAML document within parser limits");
        }
        var top = fields(root, "document", "app-id", "private-key", "exclude-users", "github");
        long appId = appId(top.get("app-id"));
        Path privateKey = privateKey(top.get("private-key"));
        Set<String> excludedUsers = Set.copyOf(optionalList(top, "exclude-users", USER));
        var sections = new LinkedHashMap<String, Section>();
        var seenRepositories = new HashSet<String>();
        mapping(top.get("github"), "github").forEach((name, node) -> sections.put(name, section(node, seenRepositories)));
        return new GithubConfig(appId, privateKey, excludedUsers, sections);
    }

    private static Section section(Node node, Set<String> seenRepositories) {
        var fields = fields(node, "github section", "repositories", "authorization", "poll-interval", "debounce");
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
        return new Section(repositories, users, teams, poll, debounce);
    }

    private static long appId(@Nullable Node node) {
        String value = scalar(node, "app-id", Tag.INT);
        if (APP_ID.matcher(value).matches()) {
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException e) {
                throw invalid("app-id is out of range");
            }
        }
        throw invalid("app-id must be a positive decimal integer");
    }

    private static Path privateKey(@Nullable Node node) {
        String value = scalar(node, "private-key", Tag.STR);
        try {
            Path path = Path.of(value);
            if (path.isAbsolute()) {
                return path;
            }
        } catch (InvalidPathException e) {
            throw invalid("private-key is not a valid path");
        }
        throw invalid("private-key must be an absolute path");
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
