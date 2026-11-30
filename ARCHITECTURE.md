# Architecture
Accepted stack: Java 25, Spring Boot 4, Maven single module initially, groupId dev.praml, artifactId pi-bridge, package dev.praml.pibridge. JVM first; GraalVM optional. Jackson, Spring JDBC, SQLite, migration tooling (verify compatibility), Spring RestClient, Spring Security OAuth2 and Java MCP SDK when needed. Virtual threads for blocking I/O. No UI, multitenancy or Spring AI initially.

GitHub worker and MCP server feed one policy engine and durable task queue. Both use the same task identity and execution service. GitHub polling initially (configurable, default 60 seconds); GitHub App with least privilege. Human-created issues are discovered automatically, but execution requires verified authorization. MCP Streamable HTTP comes later, with authenticated access and scoped permissions.

Pi adapter launches a fixed executable with argument array via ProcessBuilder, using RPC stdin/stdout and separately drained stderr. Verify actual RPC protocol and installed version. Correlate requests and events, bound message sizes, handle EOF, malformed messages, cancellation and timeouts. ProcessHandle is useful for supervision, not a security boundary. Later run agent in an OS-isolated environment with per-task workspace and restricted network.

### Local queue (0.0.2)

- The local CLI writes UUID tasks with unique per-database caller keys. Retries create new IDs with a reference to the prior attempt. There is no automatic retry.
- Xerial SQLite JDBC is the only new persistence dependency. Ordered migrations use SQLite's `user_version` and transactional DDL; the first migration is tested against the bundled SQLite engine, including rollback and concurrent opens. Unknown versions fail closed. SQLite uses synchronous FULL and the default rollback journal. Its busy handler waits at most one second per contended statement; there is no unbounded application-level retry.
- A foreground coordinator takes an exclusive OS file lock before recovery or launch and holds it through shutdown. SQLite claims use `BEGIN IMMEDIATE`, select the oldest queued row, and commit a conditional update and audit record together. All state changes commit with their audit event; no database transaction spans process I/O. A per-worker token and the expected state fence completions, in addition to immutable task IDs.
- `QUEUED → RUNNING → SUCCEEDED/FAILED` is the normal path. `QUEUED → CANCELLED` prevents claim. `RUNNING → CANCEL_REQUESTED → CANCELLED` persists the request before attempting best-effort process termination. If cancellation wins the transaction race, even a late successful result is discarded; if completion wins, cancellation observes the terminal state without changing it. On graceful shutdown the coordinator stops claiming, interrupts active executions, and records `INTERRUPTED` or honors already requested cancellation after bounded cleanup. Under exclusive ownership, restart reconciles any abandoned `RUNNING` or `CANCEL_REQUESTED` rows to `INTERRUPTED`, preserving queued rows.
- Execution slots are bounded (one by default) and run the shared one-shot RPC service in virtual threads. Recovery can determine the persisted state, not whether an old process survived or an external effect took place. See [README](README.md#local-queue) for storage, operational limits and local filesystem requirements.

### Future integrations

Repository/issue identity, approval states and per-issue uniqueness are not in the local schema. GitHub comments and labels will reflect state, not authority. Use immutable repository IDs and approval bound to issue revision/task scope. Worktrees are for Git isolation only. The trusted service will perform GitHub writes; the agent will not receive GitHub App credentials.

Future MCP tools: submit, status, events, steer, cancel; approval separate from submission and restricted to authorized owner. No arbitrary shell or path parameter. Cloudflare ingress only after security review. No automatic merge/deploy.
