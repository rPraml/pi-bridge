package dev.praml.pibridge;

import java.io.Serial;

/** Only bridge-owned diagnostics cross the CLI boundary. */
final class RpcFailure extends Exception {
    @Serial
    private static final long serialVersionUID = 1L;

    enum Kind {
        START("could not start Pi"), IO("subprocess I/O failed"),
        PROTOCOL("invalid Pi RPC record or response"), EOF("Pi closed stdout unexpectedly"),
        OUTPUT_LIMIT("Pi exceeded an output limit"), BUSY("too many outstanding requests"),
        REJECTED("Pi rejected the RPC command"), RUN_FAILED("Pi did not complete the prompt successfully"),
        EXIT("Pi exited unsuccessfully"), TIMEOUT("Pi RPC deadline exceeded"),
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
