package dev.praml.pibridge;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static dev.praml.pibridge.PiRpc.JSON;
import static dev.praml.pibridge.TaskQueue.State.CANCELLED;
import static dev.praml.pibridge.TaskQueue.State.CANCEL_REQUESTED;
import static dev.praml.pibridge.TaskQueue.State.INTERRUPTED;
import static dev.praml.pibridge.TaskQueue.State.PAUSED_RECOVERY;
import static dev.praml.pibridge.TaskQueue.State.RUNNING;
import static dev.praml.pibridge.TaskQueue.State.SUCCEEDED;
import static dev.praml.pibridge.TaskQueue.State.WAITING_QUOTA;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class QuotaStateTest {
    private static final Instant START = Instant.parse("2026-07-14T12:00:00Z");
    private static final Duration CADENCE = Duration.ofMinutes(15);
    @TempDir
    Path temp;
    private QueueDatabase database;
    private TaskQueue queue;

    @BeforeEach
    void initialize() throws Exception {
        database = new QueueDatabase(temp.resolve("queue"));
        queue = new TaskQueue(database);
    }

    @Test
    void repeatedQuotaAndLongerResetAcrossRestartUsesSameIdentityAndNoCatchUp() throws Exception {
        var initial = Objects.requireNonNull(start("shared", START));
        var id = initial.id();
        var longer = START.plus(Duration.ofMinutes(49));
        exhaust(initial, 1, START, longer);
        queue = new TaskQueue(database);
        queue.recover(START.plusSeconds(5));
        assertEquals(WAITING_QUOTA, queue.status(id).task().state());
        assertNull(probe(id, START.plus(CADENCE)));
        assertNull(probe(id, longer.minusMillis(1)));
        assertEquals(longer.toString(), info(id, longer).path("nextProbeAt").stringValue());

        var first = probe(id, longer);
        assertNotNull(first);
        assertEquals(id, first.id());
        assertEquals("", first.prompt());
        assertNull(probe(id, longer.plusSeconds(1)));
        assertNull(start("shared", longer));
        assertNotNull(start("other", longer));
        var failedAt = longer.plusSeconds(30);
        exhaust(first, 2, failedAt, failedAt.minusSeconds(1));
        assertNull(probe(id, failedAt.plus(CADENCE).minusMillis(1)));
        assertEquals(Duration.between(START, longer).toMillis(), info(id, failedAt).path("waitingMillis").longValue());

        var muchLater = failedAt.plus(Duration.ofDays(1));
        queue = new TaskQueue(database);
        queue.recover(muchLater);
        var second = probe(id, muchLater);
        assertNotNull(second);
        assertNull(probe(id, muchLater));
        assertEquals(2, info(id, muchLater).path("probeCount").intValue());
        assertEquals(3, info(id, muchLater).path("generation").intValue());
        assertEquals(Duration.between(START, muchLater).minusSeconds(30).toMillis(), info(id, muchLater).path("waitingMillis").longValue());
        assertTrue(queue.finish(second, TaskQueue.Outcome.success(JSON.createObjectNode()), false));
        assertEquals(SUCCEEDED, queue.status(id).task().state());
        assertNotNull(start("shared", muchLater));
    }

    @Test
    void unsuccessfulFallbackDelaysAnotherSuspendedTaskButNotOtherGroups() throws Exception {
        var first = Objects.requireNonNull(start("shared", START));
        exhaust(first, 1, START, START);
        var a = START.plus(CADENCE);
        var second = Objects.requireNonNull(start("shared", a));
        exhaust(second, 1, a, a);
        var due = a.plus(CADENCE);
        var running = Objects.requireNonNull(probe(first.id(), due));
        assertNull(probe(second.id(), due));
        assertNotNull(start("independent", due));

        var failedAt = due.plusSeconds(5);
        var retry = failedAt.plus(Duration.ofHours(1));
        var result = new QuotaState.Settlement(2, null, null, null, failedAt.toEpochMilli(), retry.toEpochMilli());
        assertTrue(queue.finish(running, TaskQueue.Outcome.paused("GITHUB_CODE_PROVIDER_AMBIGUOUS_RATE_LIMIT", result), false));
        queue = new TaskQueue(database);
        assertEquals(PAUSED_RECOVERY, queue.status(first.id()).task().state());
        assertNull(probe(second.id(), retry.minusMillis(1)));
        assertNotNull(probe(second.id(), retry));
    }

    @Test
    void unattendedAttemptsHaveAPersistedCeiling() throws Exception {
        var initial = Objects.requireNonNull(start("shared", START, true));
        var supervised = Objects.requireNonNull(start("other", START));
        var id = initial.id();
        exhaust(initial, 1, START, START);
        exhaust(supervised, 1, START, START);
        for (int i = 1; i <= 3; i++) {
            var due = START.plus(CADENCE.multipliedBy(i));
            queue = new TaskQueue(database);
            assertNull(nextAutomatic("shared", due.minusMillis(1)));
            assertNull(nextAutomatic("other", due)); // The loop never takes over a supervised task.
            assertEquals(id, nextAutomatic("shared", due));
            var active = Objects.requireNonNull(probe(id, due));
            assertNull(nextAutomatic("shared", due));
            exhaust(active, i + 1, due, due);
        }
        var later = START.plus(Duration.ofDays(1));
        queue = new TaskQueue(database);
        assertNull(nextAutomatic("shared", later));
        assertNull(probe(id, later));
        assertEquals(3, info(id, later).path("probeCount").intValue());
        var saved = saved(id);
        assertNull(queue.transaction(true, c -> QuotaState.claim(c, id, saved, "operator", later, false)));
    }

    @Test
    void cancellationAndUncertainAttemptsNeverReplay() throws Exception {
        var a = Objects.requireNonNull(start("shared", START));
        exhaust(a, 1, START, START);
        var stale = saved(a.id());
        assertEquals(CANCELLED, queue.cancel(a.id()).state());
        assertNull(queue.transaction(true, c -> QuotaState.claim(c, a.id(), stale, "late", START.plus(CADENCE), true)));
        assertTrue(info(a.id(), START).path("sealedCheckpoint").booleanValue());

        var b = Objects.requireNonNull(start("shared", START.plus(CADENCE)));
        exhaust(b, 1, START.plus(CADENCE), START);
        var later = START.plus(CADENCE.multipliedBy(2));
        var active = probe(b.id(), later);
        assertNotNull(active);
        assertEquals(CANCEL_REQUESTED, queue.cancel(b.id()).state());
        assertFalse(queue.beginPublication(active, publication()));
        queue = new TaskQueue(database);
        queue.recover(later);
        assertEquals(CANCELLED, queue.status(b.id()).task().state());
        assertNull(start("shared", later));
        assertNull(probe(b.id(), later.plus(CADENCE)));

        var c = Objects.requireNonNull(start("shared", later.plus(CADENCE)));
        var crashedAt = later.plus(CADENCE).plusSeconds(99);
        queue.recover(crashedAt);
        assertEquals(PAUSED_RECOVERY, queue.status(c.id()).task().state());
        assertFalse(info(c.id(), crashedAt).path("sealedCheckpoint").booleanValue());
        assertNull(start("shared", crashedAt.plus(CADENCE).minusMillis(1)));
        assertNotNull(start("shared", crashedAt.plus(CADENCE)));
        assertFalse(queue.finish(c, TaskQueue.Outcome.success(JSON.createObjectNode()), false));
    }

    @Test
    void cancellationPreservesConfirmedCooldownEvenOnTheFirstGeneration() throws Exception {
        var running = Objects.requireNonNull(start("shared", START));
        var retry = START.plus(Duration.ofMinutes(49));
        assertEquals(CANCEL_REQUESTED, queue.cancel(running.id()).state());
        var evidence = JSON
                .createObjectNode()
                .put("providerFailure", "QUOTA_EXHAUSTED")
                .put("providerStatus", 429)
                .put("providerCode", "usage_limit_reached");
        var settlement = new QuotaState.Settlement(1, null, null, evidence, START.toEpochMilli(), retry.toEpochMilli());
        assertTrue(queue.finish(running, TaskQueue.Outcome.paused("QUOTA", settlement), false));
        assertEquals(CANCELLED, queue.status(running.id()).task().state());
        assertNull(start("shared", retry.minusMillis(1)));
        assertNotNull(start("shared", retry));
    }

    @Test
    void automaticCooldownSurvivesCancellationAndBlocksSupervisedClaimsForSameGroup() throws Exception {
        var running = queue.transaction(true, c -> TaskQueue.claimGithub(c, "automatic", "reviewed", true));
        var retry = START.plus(Duration.ofMinutes(49));
        assertEquals(CANCEL_REQUESTED, queue.cancel(running.id()).state());
        var cooldown = QuotaState.Cooldown.confirmed("shared", START, retry.toEpochMilli());
        var outcome = TaskQueue.Outcome.failure("GITHUB_CODE_PROVIDER_QUOTA_EXHAUSTED", false).withCooldown(cooldown);
        assertTrue(queue.finish(running, outcome, false));

        queue = new TaskQueue(database);
        assertEquals(CANCELLED, queue.status(running.id()).task().state());
        assertNull(queue.status(running.id()).quota());
        assertNull(start("shared", retry.minusMillis(1)));
        assertNotNull(start("other", START));
        assertNotNull(start("shared", retry));
    }

    @Test
    void incompleteAccountingRemainsUncertainEvenWhenReservationsWereRecorded() throws Exception {
        var running = Objects.requireNonNull(start("shared", START));
        var diagnostics = JSON.createObjectNode().put("requestConfidence", "reserved");
        diagnostics.putObject("observed").put("requests", 3).put("completed", 2).put("usageSamples", 1).put("quotaRejections", 1);
        var settlement = new QuotaState.Settlement(1, null, null, diagnostics, START.toEpochMilli(), 0);
        assertTrue(queue.finish(running, TaskQueue.Outcome.paused("UNKNOWN", settlement), false));
        assertTrue(info(running.id(), START).path("latestAccountingUncertain").booleanValue());
    }

    @Test
    void gracefulStopAfterPublicationFenceRequiresReconciliation() throws Exception {
        var running = Objects.requireNonNull(start("shared", START));
        assertTrue(queue.beginPublication(running, publication()));
        assertTrue(queue.finish(running, TaskQueue.Outcome.failure("GITHUB_PUSH_INTERRUPTED", false), true));
        assertEquals(INTERRUPTED, queue.status(running.id()).task().state());
        assertEquals(publication(), queue.publication(running.id()));
        assertNull(probe(running.id(), START.plusSeconds(90_000)));
    }

    @Test
    void publicationIntentIsNeverReopenedEvenWhenResultWasLost() throws Exception {
        var initial = Objects.requireNonNull(start("shared", START));
        exhaust(initial, 1, START, START);
        var resumed = probe(initial.id(), START.plus(CADENCE));
        assertNotNull(resumed);
        assertTrue(queue.beginPublication(resumed, publication()));
        assertEquals(RUNNING, queue.cancel(resumed.id()).state());
        queue.recover(START.plus(CADENCE));
        assertEquals(INTERRUPTED, queue.status(resumed.id()).task().state());
        assertEquals(publication(), queue.publication(resumed.id()));
        assertNull(probe(resumed.id(), START.plusSeconds(90_000)));
        assertFalse(queue.beginPublication(resumed, publication()));
    }

    @Test
    void waitingTaskWithStaleAccountingGenerationCannotBeClaimed() throws Exception {
        var initial = Objects.requireNonNull(start("shared", START));
        exhaust(initial, 1, START, START);
        queue.transaction(true, c -> {
            try (var sql = c.createStatement()) {
                sql.executeUpdate("UPDATE quota_task SET reported_generation = NULL");
            }
            return null;
        });
        assertNull(probe(initial.id(), START.plus(CADENCE)));
        assertEquals(PAUSED_RECOVERY, queue.status(initial.id()).task().state());
        assertEquals(0, saved(initial.id()).probes());
    }

    @Test
    void staleGenerationCannotCommitItsSeal() throws Exception {
        var initial = Objects.requireNonNull(start("shared", START));
        exhaust(initial, 1, START, START);
        var resumed = probe(initial.id(), START.plus(CADENCE));
        assertNotNull(resumed);
        assertThrows(java.sql.SQLException.class, () -> exhaust(resumed, 1, START.plus(CADENCE), START));
        assertEquals(1, saved(resumed.id()).probes());
        assertEquals("seal-1", saved(resumed.id()).seal());
        assertEquals(RUNNING, queue.status(resumed.id()).task().state());
        queue.recover(START.plus(CADENCE));
        assertEquals(PAUSED_RECOVERY, queue.status(resumed.id()).task().state());
    }

    private TaskQueue.Publication publication() {
        return new TaskQueue.Publication(1, "fixture/repo", 7, 2, "main", "a".repeat(40), "b".repeat(40));
    }

    private @Nullable UUID nextAutomatic(String group, Instant now) throws Exception {
        return queue.transaction(false, c -> QuotaState.nextAutomatic(c, group, now));
    }

    private TaskQueue.@Nullable Claim start(String group, Instant now) throws Exception {
        return start(group, now, false);
    }

    private TaskQueue.@Nullable Claim start(String group, Instant now, boolean automatic) throws Exception {
        return queue.transaction(true, c -> {
            if (!QuotaState.available(c, group, now.toEpochMilli())) {
                return null;
            }
            var claim = TaskQueue.claimGithub(c, UUID.randomUUID().toString(), "original", automatic);
            var plan = new QuotaState.Plan("/fixture/" + claim.id(), group, "fixture/repo", 7, "digest", "pinned", automatic);
            QuotaState.start(c, claim.id(), plan);
            return claim;
        });
    }

    private void exhaust(TaskQueue.Claim claim, long generation, Instant at, Instant retry) throws Exception {
        var settlement = new QuotaState.Settlement(generation, "seal-" + generation, "balance", JSON.createObjectNode(), // checkpoint
                at.toEpochMilli(), retry.toEpochMilli());
        assertTrue(queue.finish(claim, TaskQueue.Outcome.waiting(settlement), false));
    }

    private QuotaState.Saved saved(UUID id) throws Exception {
        var saved = queue.transaction(false, c -> QuotaState.read(c, id));
        return Objects.requireNonNull(saved);
    }

    private TaskQueue.@Nullable Claim probe(UUID id, Instant now) throws Exception {
        var saved = saved(id);
        return queue.transaction(true, c -> QuotaState.claim(c, id, saved, UUID.randomUUID().toString(), now, true));
    }

    private tools.jackson.databind.node.ObjectNode info(UUID id, Instant now) throws Exception {
        var details = queue.transaction(false, c -> QuotaState.status(c, id, now));
        return Objects.requireNonNull(details);
    }
}
