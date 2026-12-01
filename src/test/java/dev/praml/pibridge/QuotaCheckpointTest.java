package dev.praml.pibridge;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QuotaCheckpointTest {
    private static final String ID = "fixture-session";
    private static final String FILE = "2026-01-01T00-00-00-000Z_fixture-session.jsonl";
    private static final String HEADER = """
            {"type":"session","version":3,"id":"fixture-session","timestamp":"2026-01-01T00:00:00.000Z","cwd":"/workspace"}
            """;
    private static final String USER = entry("a", "null", """
            {"role":"user","content":"original synthetic instruction"}""");
    private static final String CALL = entry("b", "\"a\"", """
            {"role":"assistant","stopReason":"toolUse","content":[{"type":"toolCall","id":"call","name":"bash","arguments":{}}]}""");
    private static final String RESULT = entry("c", "\"b\"", """
            {"role":"toolResult","toolCallId":"call","content":[{"type":"text","text":"done"}]}""");
    private static final String ERROR = entry("d", "\"c\"", """
            {"role":"assistant","stopReason":"error","provider":"fixture","model":"fixture",
            "content":[],"errorMessage":"synthetic quota"}""".replace("\n", ""));
    private static final String LOG = HEADER + USER + CALL + RESULT + ERROR;

    @TempDir
    Path temp;
    private final UUID task = UUID.randomUUID();

    @Test
    void restoresExactSessionAndIndependentGitWorkspaceAcrossReopens() throws Exception {
        Path slot = slot("slot");
        var first = QuotaCheckpoint.open(slot, task).prepare(1, null);
        assertNull(first.sessionFile());
        var work = first.workspace();
        git(work, "init", "--quiet", "--template=");
        Files.writeString(work.resolve(".gitignore"), "ignored/\n");
        Files.writeString(work.resolve("tracked"), "staged\n");
        git(work, "add", "--", ".gitignore", "tracked");
        Files.writeString(work.resolve("tracked"), "unstaged\n");
        Files.createDirectory(work.resolve("ignored"));
        Files.writeString(work.resolve("ignored/completed"), "tool effect\n");
        Files.createDirectory(work.resolve("empty"));
        Files.writeString(work.resolve("untracked"), "executable fixture\n");
        Files.setPosixFilePermissions(work.resolve("untracked"), PosixFilePermissions.fromString("rwxr-xr-x"));
        Path outside = Files.writeString(temp.resolve("outside"), "not checkpoint data");
        Files.createSymbolicLink(work.resolve("outside-link"), outside);
        Files.createSymbolicLink(work.resolve("dangling"), Path.of("missing"));
        byte[] index = Files.readAllBytes(work.resolve(".git/index"));
        Files.writeString(first.ledger(), "advisory budget artifact");
        Files.writeString(first.patch(), "unverified patch artifact");
        String seal = seal(first);
        assertThrows(IOException.class, () -> first.seal(FILE, ID));
        Files.writeString(outside, "outside changed after seal");

        var store = QuotaCheckpoint.open(slot, task);
        var second = store.prepare(3, seal);
        assertEquals(second.sessions().resolve(FILE), second.sessionFile());
        assertArrayEquals(Files.readAllBytes(first.sessions().resolve(FILE)), Files.readAllBytes(second.sessionFile()));
        assertArrayEquals(index, Files.readAllBytes(second.workspace().resolve(".git/index")));
        assertEquals("staged\n", git(second.workspace(), "show", ":tracked"));
        assertEquals("unstaged\n", Files.readString(second.workspace().resolve("tracked")));
        assertEquals("tool effect\n", Files.readString(second.workspace().resolve("ignored/completed")));
        assertEquals("executable fixture\n", Files.readString(second.workspace().resolve("untracked")));
        assertTrue(Files.isExecutable(second.workspace().resolve("untracked")));
        assertTrue(Files.isDirectory(second.workspace().resolve("empty")));
        assertEquals(outside, Files.readSymbolicLink(second.workspace().resolve("outside-link")));
        assertEquals(Path.of("missing"), Files.readSymbolicLink(second.workspace().resolve("dangling")));
        assertEquals(0, Files.size(second.ledger()));
        assertEquals(0, Files.size(second.patch()));
        assertEquals("advisory budget artifact", Files.readString(first.ledger()));
        Files.writeString(second.workspace().resolve("tracked"), "resumed work\n");
        assertEquals("unstaged\n", Files.readString(first.workspace().resolve("tracked")));
        Files.writeString(second.sessions().resolve(FILE), LOG.replace(ID, "other"));
        assertThrows(IOException.class, () -> second.seal(FILE, "other"));
        Files.writeString(second.sessions().resolve(FILE), LOG);
        String nextSeal = second.seal(FILE, ID);
        assertEquals("resumed work\n", Files.readString(store.prepare(4, nextSeal).workspace().resolve("tracked")));
        assertEquals("outside changed after seal", Files.readString(outside));
    }

    @Test
    void rejectsUnprovisionedSharedAliasedOrOtherTaskSlots() throws Exception {
        assertThrows(IOException.class, () -> QuotaCheckpoint.open(temp.resolve("missing"), task));
        assertThrows(IOException.class, () -> QuotaCheckpoint.open(Path.of("relative"), task));
        Path slot = slot("slot");
        var link = Files.createSymbolicLink(temp.resolve("alias"), slot);
        assertThrows(IOException.class, () -> QuotaCheckpoint.open(link, task));
        var parentLink = Files.createSymbolicLink(temp.resolve("ancestor"), temp);
        assertThrows(IOException.class, () -> QuotaCheckpoint.open(parentLink.resolve("slot"), task));
        assertThrows(IOException.class, () -> QuotaCheckpoint.open(slot.resolve("..").resolve("slot"), task));
        Files.setPosixFilePermissions(slot, PosixFilePermissions.fromString("rwxr-x---"));
        assertThrows(IOException.class, () -> QuotaCheckpoint.open(slot, task));
        Files.setPosixFilePermissions(slot, PosixFilePermissions.fromString("rwx------"));
        QuotaCheckpoint.open(slot, task);
        assertThrows(IOException.class, () -> QuotaCheckpoint.open(slot, UUID.randomUUID()));
    }

    @Test
    void rejectsMissingOrTamperedCheckpointsAndNeverReusesAnInterruptedGeneration() throws Exception {
        Path slot = slot("slot");
        var first = QuotaCheckpoint.open(slot, task).prepare(1, null);
        var data = Files.writeString(first.workspace().resolve("data"), "before");
        String seal = seal(first);
        var reopened = QuotaCheckpoint.open(slot, task);
        assertThrows(IOException.class, () -> reopened.prepare(2, null));
        assertThrows(IOException.class, () -> reopened.prepare(2, "opaque but invalid"));
        assertThrows(IOException.class, () -> reopened.prepare(2, "x".repeat(1000)));
        var foreign = QuotaCheckpoint.open(slot("foreign"), UUID.randomUUID());
        var foreignFirst = foreign.prepare(1, null);
        Files.writeString(foreignFirst.workspace().resolve("data"), "before");
        seal(foreignFirst);
        assertThrows(IOException.class, () -> foreign.prepare(2, seal));

        Files.writeString(data, "after!");
        assertThrows(IOException.class, () -> reopened.prepare(2, seal));
        Files.writeString(data, "before");
        Files.delete(first.sessions().resolve(FILE));
        assertThrows(IOException.class, () -> reopened.prepare(2, seal));
        Files.writeString(first.sessions().resolve(FILE), LOG.replace("synthetic quota", "synthetic failure"));
        assertThrows(IOException.class, () -> reopened.prepare(2, seal));
        Files.writeString(first.sessions().resolve(FILE), LOG);

        var interrupted = reopened.prepare(2, seal);
        Files.writeString(interrupted.workspace().resolve("intermediate"), "possibly incomplete effect");
        var restarted = QuotaCheckpoint.open(slot, task);
        assertThrows(IOException.class, () -> restarted.prepare(2, seal));
        assertThrows(IOException.class, () -> restarted.prepare(3, null));
        var inspection = restarted.attempt(2);
        assertEquals("possibly incomplete effect", Files.readString(inspection.workspace().resolve("intermediate")));
        assertThrows(IOException.class, () -> inspection.seal(FILE, ID));
        assertFalse(Files.exists(restarted.attempt(1).workspace().resolve("intermediate")));
    }

    @Test
    void rejectsLinksAtMountRootsAndSessionFilesAndUnsupportedWorkspaceInodes() throws Exception {
        var attempt = QuotaCheckpoint.open(slot("slot"), task).prepare(1, null);
        Path outside = Files.writeString(temp.resolve("outside.jsonl"), LOG);
        Path session = attempt.sessions().resolve(FILE);
        assertThrows(IOException.class, () -> attempt.seal("../outside.jsonl", ID));
        Files.createSymbolicLink(session, outside);
        assertThrows(IOException.class, () -> attempt.seal(FILE, ID));
        Files.delete(session);
        Files.createLink(session, outside);
        assertThrows(IOException.class, () -> attempt.seal(FILE, ID));
        Files.delete(session);
        Files.writeString(session, LOG);
        Path extra = Files.writeString(attempt.sessions().resolve("unexpected.jsonl"), LOG);
        assertThrows(IOException.class, () -> attempt.seal(FILE, ID));
        Files.delete(extra);
        Path work = attempt.workspace();
        Files.delete(work);
        Files.createSymbolicLink(work, temp);
        assertThrows(IOException.class, () -> attempt.seal(FILE, ID));
        Files.delete(work);
        Files.createDirectory(work);
        Path hardLink = Files.createLink(work.resolve("hardlink"), outside);
        assertThrows(IOException.class, () -> attempt.seal(FILE, ID));
        Files.delete(hardLink);
        Path fifo = work.resolve("fifo");
        assertEquals(0, new ProcessBuilder("/usr/bin/mkfifo", fifo.toString()).start().waitFor());
        assertThrows(IOException.class, () -> attempt.seal(FILE, ID));
        Files.delete(fifo);
        assertEquals(LOG, Files.readString(outside));
        attempt.seal(FILE, ID);
    }

    @Test
    void refusesMalformedOrUnsettledSessionLogs() throws Exception {
        var attempt = QuotaCheckpoint.open(slot("slot"), task).prepare(1, null);
        var file = attempt.sessions().resolve(FILE);
        var invalidLogs = List.of(LOG.stripTrailing(), LOG + "\n", LOG + "{}\n", LOG + "{", // torn or malformed
                LOG.replace("\"version\":3", "\"version\":3,\"version\":3"), LOG.replace("\"version\":3", "\"version\":2"), // version
                LOG.replace("/workspace", "/other"), LOG.replace(ID, "other"), // wrong identity
                HEADER + USER + CALL + ERROR.replace("\"parentId\":\"c\"", "\"parentId\":\"b\""), // missing tool result
                HEADER + USER + CALL + RESULT.replace("toolCallId\":\"call", "toolCallId\":\"unknown") + ERROR, // wrong tool result
                LOG.replace("\"id\":\"d\"", "\"id\":\"c\""), LOG.replace("\"parentId\":\"c\"", "\"parentId\":\"d\""), // tree
                LOG.replace("\"stopReason\":\"error\"", "\"stopReason\":\"stop\""), LOG.replace("synthetic quota", "  "), // wrong outcome
                LOG.replace("}\n", "} {}\n"));
        for (String invalid : invalidLogs) {
            // Deliberately never print the transcript if validation accepts it.
            Files.writeString(file, invalid);
            assertThrows(IOException.class, () -> attempt.seal(FILE, ID));
        }
        byte[] brokenUtf8 = LOG.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        brokenUtf8[5] = (byte) 0xff;
        Files.write(file, brokenUtf8);
        assertThrows(IOException.class, () -> attempt.seal(FILE, ID));
        seal(attempt);
    }

    @Test
    void enforcesFileSessionAggregateAndArtifactLimits() throws Exception {
        var attempt = QuotaCheckpoint.open(slot("slot"), task).prepare(1, null);
        var session = attempt.sessions().resolve(FILE);
        sized(session, QuotaCheckpoint.SESSION_LIMIT + 1);
        assertThrows(IOException.class, () -> attempt.seal(FILE, ID));
        Files.writeString(session, LOG.replace("synthetic quota", "x".repeat(4 << 20)));
        assertThrows(IOException.class, () -> attempt.seal(FILE, ID));
        Files.writeString(session, LOG);
        var big = attempt.workspace().resolve("big");
        sized(big, QuotaCheckpoint.FILE_LIMIT + 1);
        assertThrows(IOException.class, () -> attempt.seal(FILE, ID));
        Files.delete(big);
        for (int i = 0; i < QuotaCheckpoint.DATA_LIMIT / QuotaCheckpoint.FILE_LIMIT; i++) {
            sized(attempt.workspace().resolve("sparse-" + i), QuotaCheckpoint.FILE_LIMIT);
        }
        var aggregate = assertThrows(IOException.class, () -> attempt.seal(FILE, ID));
        assertEquals("checkpoint data limit exceeded", aggregate.getMessage());
        try (var files = Files.newDirectoryStream(attempt.workspace())) {
            for (Path file : files) {
                Files.delete(file);
            }
        }
        sized(attempt.ledger(), 4097);
        assertThrows(IOException.class, () -> attempt.seal(FILE, ID));
        sized(attempt.ledger(), 0);
        sized(attempt.patch(), TaskQueue.EXECUTION_PATCH_LIMIT + 1);
        assertThrows(IOException.class, () -> attempt.seal(FILE, ID));
        sized(attempt.patch(), 0);
        attempt.seal(FILE, ID);
    }

    @Test
    void retentionLimitCountsUnsealedGenerationsAndKeepsPriorData() throws Exception {
        var store = QuotaCheckpoint.open(slot("slot"), task);
        var first = store.prepare(1, null);
        String seal = seal(first);
        for (int i = 2; i <= QuotaCheckpoint.GENERATION_LIMIT; i++) {
            store.prepare(i, seal); // Explicit fixture authorization; never selected by directory discovery.
        }
        var failure = assertThrows(IOException.class, () -> store.prepare(QuotaCheckpoint.GENERATION_LIMIT + 1, seal));
        assertEquals("checkpoint generation retention limit reached", failure.getMessage());
        assertEquals(LOG, Files.readString(store.attempt(1).sessions().resolve(FILE)));
    }

    private Path slot(String name) throws IOException {
        var permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        return Files.createDirectory(temp.resolve(name), permissions);
    }

    private static String seal(QuotaCheckpoint.Attempt attempt) throws IOException {
        Files.writeString(attempt.sessions().resolve(FILE), LOG);
        return attempt.seal(FILE, ID);
    }

    private static String entry(String id, String parent, String message) {
        return """
                {"type":"message","id":"%s","parentId":%s,"timestamp":"2026-01-01T00:00:00.000Z","message":%s}
                """.formatted(id, parent, message);
    }

    private static void sized(Path file, long size) throws IOException {
        try (var data = new RandomAccessFile(file.toFile(), "rw")) {
            data.setLength(size);
        }
    }

    private String git(Path workspace, String... args) throws Exception {
        var command = new ArrayList<>(List.of("/usr/bin/git", "-c", "core.hooksPath=/dev/null"));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).directory(workspace.toFile()).redirectErrorStream(true);
        process.environment().clear();
        process.environment().put("HOME", temp.toString());
        process.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        var child = process.start();
        var output = new String(child.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, child.waitFor(), output);
        return output;
    }
}
