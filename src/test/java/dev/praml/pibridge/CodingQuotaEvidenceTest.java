package dev.praml.pibridge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.node.ObjectNode;

import static dev.praml.pibridge.PiRpc.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CodingQuotaEvidenceTest {
    @TempDir
    Path temp;
    private final CodingBudget budget = CodingBudget.configure(Map.of(), Duration.ofSeconds(60));

    @Test
    void onlyTypedPrimaryQuotaAndAllowlistedNumericEvidenceCrossTheFence() throws Exception {
        var entry = ledger()
                .put("providerStatus", 429)
                .put("providerCode", "usage_limit_reached")
                .put("providerAttemptKind", "PRIMARY")
                .put("providerRetryAtMillis", 4_000_000_000_000L)
                .put("providerFailure", "QUOTA_EXHAUSTED")
                .put("quotaRejections", 1)
                .put("providerBody", "not exported");
        var snapshot = read(entry);
        assertTrue(snapshot.settledPrimaryQuota());
        assertTrue(snapshot.knownOrRejected());
        assertTrue(snapshot.advances(null));
        assertFalse(snapshot.diagnostics().toString().contains("not exported"));
        assertEquals(4_000_000_000_000L, snapshot.retryAtMillis());
        assertEquals(0, read(entry.deepCopy().put("providerRetryAtMillis", -1)).retryAtMillis());
        assertEquals(0, read(entry.deepCopy().put("providerRetryAtMillis", Long.MAX_VALUE)).retryAtMillis());
        assertFalse(read(entry.deepCopy().put("providerStatus", 401)).settledPrimaryQuota());
        assertFalse(read(entry.deepCopy().put("providerAttemptKind", "COMPACTION")).settledPrimaryQuota());
        assertFalse(read(entry.deepCopy().put("providerCode", "different")).settledPrimaryQuota());
        var accounting = snapshot.diagnostics().path("observed");
        assertEquals(2, accounting.path("requests").longValue());
        var otherFailures = List.of("AUTH_OR_ENTITLEMENT", "BILLING_CONFIGURATION", "RATE_LIMITED", // no automatic suspension
                "AMBIGUOUS_RATE_LIMIT", "PROVIDER_ERROR", "INTERRUPTED");
        for (String failure : otherFailures) {
            var rejected = read(entry.deepCopy().put("providerFailure", failure));
            assertFalse(rejected.settledPrimaryQuota());
            assertEquals(failure, rejected.diagnostics().path("providerFailure").asString());
        }
        assertFalse(read(ledger().put("providerStatus", 500)).settledPrimaryQuota());
        assertFalse(read(ledger().put("providerStatus", 999)).diagnostics().has("providerStatus"));
    }

    @Test
    void malformedOrRegressedBalancesCannotGrantFreshBudget() throws Exception {
        assertNull(budget.read(temp.resolve("missing"), 0, 0).balance());
        assertNull(read(ledger().put("version", 2)).balance());
        assertNull(read(ledger().put("requests", -1)).balance());
        assertNull(read(ledger().put("requests", Long.MAX_VALUE)).balance());
        assertNull(read(ledger().put("requests", "2")).balance());
        assertNull(read(ledger().put("requests", 0)).balance());
        assertNull(read(ledger().put("compactions", 4)).balance());
        assertNull(read(ledger().put("quotaRejections", 4)).balance());
        assertNull(read(ledger().put("usageSamples", 4)).balance());
        assertNull(read(ledger().put("costSamples", 4)).balance());
        assertNull(read(ledger().put("cost", -1)).balance());
        assertFalse(read(ledger().put("completed", 1)).completeAccounting());
        assertFalse(read(ledger().put("requests", 201).put("completed", 201)).completeAccounting());
        assertFalse(read(ledger()).knownOrRejected());
        var current = ledger().put("quotaRejections", 1);
        assertTrue(read(current).advances(ledger().put("requests", 1).put("completed", 1).toString()));
        assertFalse(read(current).advances(ledger().toString()));
        assertFalse(read(current).advances(ledger().put("input", 999).toString()));
        assertFalse(read(current).advances(ledger().put("requests", 1).put("cost", 3).toString()));
        assertNull(read(ledger().put("stop", "not a stop")).balance());
        assertNull(read(ledger().put("providerBody", "x".repeat(4100))).balance());
        var file = temp.resolve("garbled");
        Files.writeString(file, "{\"incomplete\":");
        assertFalse(budget.read(file, 0, 0).advances(null));
    }

    @Test
    void registryPermitsOnlyTheSameCanonicalQueueForAGroup() throws Exception {
        var other = Files.createDirectory(temp.resolve("other"));
        var permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        var dir = QuotaRegistry.directory(Files.createDirectory(temp.resolve("registry"), permissions).toString());
        assertThrows(IOException.class, () -> QuotaRegistry.directory(other.toString()));
        Files.createSymbolicLink(temp.resolve("alias"), dir);
        assertThrows(IOException.class, () -> QuotaRegistry.directory(temp.resolve("alias").toString()));
        String a = "a".repeat(64);
        String b = "b".repeat(64);
        assertThrows(IOException.class, () -> QuotaRegistry.bind(dir, "group", a, false));
        QuotaRegistry.bind(dir, "group", a, true);
        QuotaRegistry.bind(dir, "group", a, false);
        QuotaRegistry.bind(dir, "group", a, true);
        assertThrows(IOException.class, () -> QuotaRegistry.bind(dir, "group", b, true));
        assertThrows(IllegalArgumentException.class, () -> QuotaRegistry.bind(dir, "../escape", a, true));
        QuotaRegistry.bind(dir, "different", b, true);
        Files.createLink(dir.resolve("group-duplicate"), dir.resolve("group-different"));
        assertThrows(IOException.class, () -> QuotaRegistry.bind(dir, "different", b, false));
    }

    private CodingBudget.Snapshot read(ObjectNode entry) throws IOException {
        var file = temp.resolve("ledger.json");
        Files.writeString(file, entry.toString());
        return budget.read(file, 13, 19);
    }

    private static ObjectNode ledger() {
        var doc = JSON
                .createObjectNode()
                .put("version", 1)
                .put("activeMillis", 12)
                .put("requests", 2)
                .put("completed", 2)
                .put("compactions", 0)
                .put("repairs", 0)
                .put("usageSamples", 1)
                .put("costSamples", 1)
                .put("input", 13)
                .put("output", 5)
                .put("cacheRead", 12)
                .put("cacheWrite", 0)
                .put("cost", 0.001)
                .putNull("stop");
        doc.putArray("warnings");
        return doc;
    }
}
