package dev.praml.pibridge;

import java.math.BigDecimal;
import java.time.Instant;

record IssueAssignment(long comment, Instant created, String proof, String prompt, Options options, boolean followUp, boolean fenced) {
    record Options(NativePiRunner.Profile profile, boolean review, BigDecimal budget) {
        Options {
            budget = budget.stripTrailingZeros();
        }
    }

    boolean follows(IssueAssignment previous) {
        int compared = created.compareTo(previous.created);
        return compared > 0 || (compared == 0 && comment > previous.comment);
    }
}
