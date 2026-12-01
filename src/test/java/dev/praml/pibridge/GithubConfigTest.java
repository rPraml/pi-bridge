package dev.praml.pibridge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GithubConfigTest {
    private static final String VALID = """
            github:
              'Mixed.Name / 東京':
                repositories: [Org/Repo, Other/.GitHub]
                authorization:
                  users: [Certain-User, certain-user]
            """;
    private static final String SECTION = "Mixed.Name / 東京";
    private static final String MARKER = "SYNTHETIC_SENSITIVE_MARKER";

    @TempDir
    Path temp;

    @Test
    void readsNamedSectionsAndNormalizesGitHubIdentifiers() throws IOException {
        GithubConfig config = load("exclude-users: [Bridge, 'Worker[bot]']\n" + VALID + """
                  another section:
                    repositories: [Some-Owner/Project_2]
                    authorization: {teams: [Other-Org/Release-Team]}
                    poll-interval: PT0.5S
                    debounce: 0s
                """);
        assertEquals(Set.of("bridge", "worker[bot]"), config.excludedUsers());
        assertEquals(Set.of(SECTION, "another section"), config.sections().keySet());
        var firstRepos = List.of("org/repo", "other/.github");
        var first = new GithubConfig.Section(firstRepos, Set.of("certain-user"), Set.of(), Duration.ofSeconds(15), Duration.ofSeconds(60));
        assertEquals(first, config.sections().get(SECTION));
        var teams = Set.of("other-org/release-team");
        var second = new GithubConfig.Section(List.of("some-owner/project_2"), Set.of(), teams, Duration.ofMillis(500), Duration.ZERO);
        assertEquals(second, config.sections().get("another section"));
        assertThrows(UnsupportedOperationException.class, config.sections()::clear);
        assertThrows(UnsupportedOperationException.class, config.excludedUsers()::clear);
        var section = Objects.requireNonNull(config.sections().get(SECTION));
        assertThrows(UnsupportedOperationException.class, section.repositories()::clear);
        assertThrows(UnsupportedOperationException.class, section.users()::clear);
    }

    @Test
    void acceptsMillisecondsAndInclusiveDurationCeiling() throws IOException {
        GithubConfig config = load(VALID + "    poll-interval: 250\n    debounce: 1h\n");
        var section = Objects.requireNonNull(config.sections().get(SECTION));
        assertEquals(Duration.ofMillis(250), section.pollInterval());
        assertEquals(Duration.ofHours(1), section.debounce());
        assertEquals(Set.of(), config.excludedUsers());
    }

    @Test
    void automaticScopeIsSeparateAndRequiresAProtectedLocalFile() throws Exception {
        var defaults = load(VALID);
        assertFalse(defaults.riskAccepted());
        assertNull(defaults.dispatch());
        assertTrue(Objects.requireNonNull(defaults.sections().get(SECTION)).automaticBases().isEmpty());

        String base = "a".repeat(40);
        String optIn = "    automatic-dispatch: {Org/Repo: " + base + "}\n";
        String profile = """
                automatic-dispatch-risk-acceptance: owner-approved
                automatic-dispatch:
                  image: reviewed:local
                  model: openai-codex/test-model
                  verification-argv: [/usr/bin/env, -u, PI_CODING_AGENT_DIR, mvn, -o, verify]
                """;
        var permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        Path file = Files.createFile(temp.resolve("trusted.yaml"), permissions);
        Files.writeString(file, VALID + optIn + profile);
        var snapshot = GithubDispatchLoop.enabled(file);
        assertEquals(base, Objects.requireNonNull(snapshot.config().sections().get(SECTION)).automaticBases().get("org/repo"));
        assertEquals(List.of("/usr/bin/env", "-u", "PI_CODING_AGENT_DIR", "mvn", "-o", "verify"), Objects
                .requireNonNull(snapshot.config().dispatch())
                .verification());
        assertInvalid(VALID + optIn.replace("Org/Repo", "Org/Unlisted") + profile);
        assertInvalid(VALID + optIn.replace(base, "invalid-base") + profile);
        assertInvalid(VALID + optIn + profile.replace("owner-approved", "true"));
        var alias = Files.createSymbolicLink(temp.resolve("alias.yaml"), file);
        assertThrows(GithubDispatchLoop.Disabled.class, () -> GithubDispatchLoop.enabled(alias));
        Files.createLink(temp.resolve("shared.yaml"), file);
        assertThrows(GithubDispatchLoop.Disabled.class, () -> GithubDispatchLoop.enabled(file));
    }

    @Test
    void quotaAvailabilityAndFallbackAreIndependentOfNewWorkAndRiskAcceptance() throws IOException {
        var defaults = load(VALID);
        assertFalse(defaults.quotaAvailability());
        assertFalse(defaults.quotaContinuationFallback());
        var enabled = load(VALID + "quota-availability: owner-enabled\nquota-continuation-fallback: owner-approved\n");
        assertTrue(enabled.quotaAvailability());
        assertTrue(enabled.quotaContinuationFallback());
        assertFalse(enabled.riskAccepted());
        assertNull(enabled.dispatch());
        assertInvalid(VALID + "quota-availability: true\n");
        assertInvalid(VALID + "quota-continuation-fallback: owner-enabled\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {"poll-interval: 0s", "poll-interval: -1s", "poll-interval: PT1H0.001S", // poll bounds
            "debounce: -1ns", "debounce: 3600001ms", "debounce: 999999999999999999999d", // debounce bounds
            "debounce: null", "debounce: 1.5", "debounce: SYNTHETIC_SENSITIVE_MARKER", "collection-window: 60s"})
    void rejectsInvalidDurationsAndOldKey(String field) throws IOException {
        assertInvalid(VALID + "    " + field + "\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {"app-id: 123", "private-key: /synthetic/obsolete.pem"})
    void rejectsRetiredAppCredentialFields(String field) throws IOException {
        assertInvalid(VALID + field + "\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "Org/Repo", "[null]", "[Org]", "[Org/Repo/Extra]", "[Org/..]", "['Org/ Repo']", "[Org/Repo, ORG/REPO]"})
    void rejectsInvalidRepositoryLists(String repositories) throws IOException {
        assertInvalid(VALID.replace("[Org/Repo, Other/.GitHub]", repositories));
    }

    @Test
    void rejectsCaseInsensitiveRepositoryDuplicatesAcrossSections() throws IOException {
        assertInvalid(VALID + """
                  another:
                    repositories: [ORG/REPO]
                    authorization: {users: [example]}
                """);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{users: [], teams: []}", "{users: example}", "{users: null}", "{users: [false]}", // shape
            "{users: ['']}", "{users: [User/Name]}", "{teams: [Team]}", "{teams: [Org/Team/Member]}", // identifiers
            "{users: [example], roles: []}", "[]"})
    void rejectsInvalidAuthorization(String authorization) throws IOException {
        assertInvalid(VALID.replace("authorization:\n      users: [Certain-User, certain-user]", "authorization: " + authorization));
    }

    @Test
    void rejectsMissingFieldsAndWrongShapes() throws IOException {
        assertInvalid("exclude-users: [bridge]\n");
        assertInvalid("github: []\n");
        assertInvalid(VALID.replace("    repositories: [Org/Repo, Other/.GitHub]\n", ""));
        assertInvalid(VALID.replace("    authorization:\n      users: [Certain-User, certain-user]\n", ""));
        assertInvalid(VALID + "exclude-users: worker\n");
        assertInvalid(VALID + "exclude-users: null\n");
    }

    @Test
    void rejectsUnknownAndDuplicateMappingFieldsAtEveryLevel() throws IOException {
        assertInvalid(VALID + MARKER + ": syntax-is-valid\n");
        assertInvalid(VALID + "    " + MARKER + ": syntax-is-valid\n");
        assertInvalid(VALID + "github: {}\n");
        assertInvalid(VALID + "  'Mixed.Name / 東京': {}\n");
        assertInvalid(VALID + "    'repositories': [org/another]\n");
        assertInvalid(VALID + "      users: [another-user]\n");
    }

    @Test
    void rejectsUnsafeOrMalformedYamlWithoutParserDiagnostics() throws IOException {
        assertInvalid(VALID + "---\n" + VALID);
        assertInvalid(VALID + "exclude-users: [" + MARKER + "\n");
        assertInvalid(VALID.replace("Org/Repo", "!!java.lang.String " + MARKER));
        assertInvalid(VALID.replace("Org/Repo", "!custom Org/Repo"));
        assertInvalid(VALID + "<<: {exclude-users: [example]}\n");
        assertInvalid(VALID + "? [complex, key]\n: value\n");
        assertInvalid(VALID.replace("Certain-User, certain-user", "&user Certain-User, *user"));
        assertInvalid(VALID.replace("Org/Repo", "&repo Org/Repo"));
        assertInvalid(VALID.replace("[Certain-User, certain-user]", "&users [Certain-User]") + "exclude-users: *users\n");
        assertInvalid("github: &recursive {self: *recursive}\n");
        assertInvalid(VALID + "exclude-users: " + "[".repeat(32) + "]".repeat(32));
    }

    @Test
    void enforcesByteLimitAndRejectsBadUtf8() throws IOException {
        String padded = VALID + "#" + "x".repeat(64 * 1024 - 1 - VALID.getBytes(StandardCharsets.UTF_8).length);
        assertTrue(load(padded).sections().containsKey(SECTION));
        assertInvalid(padded + "x");
        Path file = Files.write(temp.resolve("bad-utf8.yaml"), new byte[]{(byte) 0xc3, 0x28});
        assertThrows(IllegalArgumentException.class, () -> GithubConfig.load(file));
    }

    @Test
    void missingFileIsAnIoFailure() {
        assertThrows(IOException.class, () -> GithubConfig.load(temp.resolve("missing.yaml")));
    }

    private GithubConfig load(String yaml) throws IOException {
        return GithubConfig.load(Files.writeString(temp.resolve("github.yaml"), yaml));
    }

    private void assertInvalid(String yaml) {
        var failure = assertThrows(IllegalArgumentException.class, () -> load(yaml));
        String message = Objects.requireNonNull(failure.getMessage());
        assertTrue(message.startsWith("Invalid GitHub configuration: "));
        assertFalse(message.contains(MARKER));
        assertNull(failure.getCause());
    }
}
