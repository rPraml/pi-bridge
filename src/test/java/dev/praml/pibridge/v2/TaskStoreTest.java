package dev.praml.pibridge.v2;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskStoreTest {
    @TempDir Path temp;

    @Test
    void createsAndResumesWithoutMigratingLegacySchema() throws Exception {
        Path db = temp.resolve("tasks.db");
        java.util.UUID id;
        try (var store = new TaskStore(db)) {
            var task = store.create("rPraml/pi-bridge", 30, "pi-bridge/issue-30", temp.resolve("issue-30"));
            id = task.id();
            assertEquals(TaskStore.State.PENDING, task.state());
            assertThrows(java.sql.SQLException.class, () ->
                    store.create("rPraml/pi-bridge", 30, "duplicate", temp.resolve("another")));
            assertTrue(store.transition(id, TaskStore.State.PENDING, TaskStore.State.RUNNING));
            assertFalse(store.transition(id, TaskStore.State.PENDING, TaskStore.State.FAILED));
            store.setSession(id, temp.resolve("session.jsonl").toString());
            store.setPullRequest(id, 36);
        }
        try (var reopened = new TaskStore(db)) {
            var task = reopened.get(id).orElseThrow();
            assertEquals(TaskStore.State.RUNNING, task.state());
            assertEquals(36L, task.prNumber());
            assertTrue(task.sessionPath().endsWith("session.jsonl"));
            assertEquals(id, reopened.find("rPraml/pi-bridge", 30).orElseThrow().id());
        }
    }
}
