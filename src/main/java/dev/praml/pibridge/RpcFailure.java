package dev.praml.pibridge;

import java.io.Serial;

/**
 * Only bridge-owned diagnostics cross the CLI boundary.
 */
final class RpcFailure extends Exception {
    @Serial
    private static final long serialVersionUID = 1L;

    enum Kind {
        // Process startup and transport.
        START("could not start Pi"), IO("subprocess I/O failed"), PROTOCOL("invalid Pi RPC record or response"),
        // Bounded input and output.
        EOF("Pi closed stdout unexpectedly"), OUTPUT_LIMIT("Pi exceeded an output limit"), BUSY("too many outstanding requests"),
        // RPC outcomes.
        REJECTED("Pi rejected the RPC command"), RUN_FAILED("Pi did not complete the prompt successfully"),
        // Process exit and deadlines.
        EXIT("Pi exited unsuccessfully"), TIMEOUT("Pi RPC deadline exceeded"),
        // Local cancellation and cleanup.
        CANCELLED("Pi RPC cancelled"), CLEANUP("local subprocess cleanup failed");

        final String diagnostic;

        Kind(String diagnostic) {
            this.diagnostic = diagnostic;
        }
    }

    final Kind kind;

    RpcFailure(Kind kind) {
        super(kind.diagnostic);
        this.kind = kind;
    }
}
