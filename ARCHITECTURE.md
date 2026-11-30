# Architecture
Accepted stack: Java 25, Spring Boot 4, Maven single module initially, groupId dev.praml, artifactId pi-bridge, package dev.praml.pibridge. The JVM build and Linux GraalVM Native Image are both verified at runtime. Jackson, Spring JDBC, SQLite, migration tooling (verify compatibility), Spring RestClient, Spring Security OAuth2 and Java MCP SDK when needed. Virtual threads for blocking I/O. No UI, multitenancy or Spring AI initially.

GitHub worker and MCP server feed one policy engine and durable task queue. Both use the same task identity and execution service. GitHub polling is configurable per section (default 15 seconds); authenticated host `gh api` with the dedicated Linux user's existing GitHub.com login. Human-created issues are discovered automatically, but execution requires verified authorization. MCP Streamable HTTP comes later, with authenticated access and scoped permissions.

Pi adapter launches a fixed executable with argument array via ProcessBuilder, using RPC stdin/stdout and separately drained stderr. Verify actual RPC protocol and installed version. Correlate requests and events, bound message sizes, handle EOF, malformed messages, cancellation and timeouts. ProcessHandle is useful for local supervision, not a security boundary. The opt-in Docker worker adds OS isolation without moving the bridge or queue into Docker.

### Local queue (0.0.2)

- The local CLI writes UUID tasks with unique per-database caller keys. Retries create new IDs with a reference to the prior attempt. There is no automatic retry.
- Xerial SQLite JDBC is the only new persistence dependency. Ordered migrations use SQLite's `user_version` and transactional DDL; the first migration is tested against the bundled SQLite engine, including rollback and concurrent opens. Unknown versions fail closed. SQLite uses synchronous FULL and the default rollback journal. Its busy handler waits at most one second per contended statement; there is no unbounded application-level retry.
- A foreground coordinator takes an exclusive OS file lock before recovery or launch and holds it through shutdown. SQLite claims use `BEGIN IMMEDIATE`, select the oldest queued row, and commit a conditional update and audit record together. All state changes commit with their audit event; no database transaction spans process I/O. A per-worker token and the expected state fence completions, in addition to immutable task IDs.
- `QUEUED → RUNNING → SUCCEEDED/FAILED` is the normal path. `QUEUED → CANCELLED` prevents claim. `RUNNING → CANCEL_REQUESTED → CANCELLED` persists the request before attempting best-effort process termination. If cancellation wins the transaction race, even a late successful result is discarded; if completion wins, cancellation observes the terminal state without changing it. On graceful shutdown the coordinator stops claiming, interrupts active executions, and records `INTERRUPTED` or honors already requested cancellation after bounded cleanup. Under exclusive ownership, restart reconciles any abandoned `RUNNING` or `CANCEL_REQUESTED` rows to `INTERRUPTED`, preserving queued rows.
- Execution slots are bounded (one by default) and run the shared one-shot RPC service in virtual threads. Recovery can determine the persisted state, not whether an old process survived or an external effect took place. See [README](README.md#local-queue) for storage, operational limits and local filesystem requirements.

### Docker worker (issue #3)

- Same foreground coordinator, SQLite queue, lock, state machine and Pi JSONL exchange. The separate `worker docker` mode uses one slot and a trusted local image with fixed launch flags; there is no local-process fallback. Pi's four coding tools are enabled only in this mode. Extensions, project instruction discovery, sessions, skills and MCP stay disabled.
- Host-side Docker CLI uses a fixed path, explicit Unix socket, clean environment and bounded management calls. Create and attach/start are separate: an interrupted create cannot on its own run a container. RPC uses attached stdin/stdout/stderr; terminal state follows force-removal by container ID. A cancelled or timed-out attach cannot be mistaken for container cleanup. An ambiguous create/removal stops the worker and leaves the task for recovery.
- Schema v2 adds only a Docker binding (engine ID, canonical socket, random queue scope). Under the worker lock a restart removes all containers labeled with its scope before reconciling SQLite or claiming backlog. Between attempts the worker also periodically sweeps for late creates that were not visible during startup. A hard kill during prepare/create may leave a stopped container, and a hard kill during execution may leave a running one until recovery. An unavailable or changed daemon cannot be reconciled by this process. No implicit replay.
- Per-attempt tmpfs workspaces are new and bounded; a daemon-owned named volume persists build caches per queue. Only selected credential file inodes are bound from the host. Pi 1.7.0 writes refreshed auth to the same file under a lock in the containing directory; that directory is container-local. Shared auth use across host processes or queues is unsupported. OpenSSH uses the explicit key and existing host key list without agent forwarding. Access controls on repositories remain server-side.

### Supervised GitHub intake (issue #8)

- A standalone CLI poller invokes fixed `gh api` arguments on the host. Each section is its own user/team authorization union. Repository, team, observer and user bindings use numeric IDs. Current membership is checked with the host login's visibility of the team's organization. Only comments are instruction sources. Reaction approval is timestamp- and snapshot-bound; status reactions are not authority.
- Schema v3 adds the source ledger, repository baselines, per-thread deadlines, authorization audit, and a GitHub origin marker. Polling observes and persists but never queues executable work. A separate lock serializes GitHub observations and fresh supervised revalidation; it is released before execution so polling can collect the next batch during the run.
- Local retries and ordinary workers cannot bypass the exact-digest gate or claim GitHub work.

### Supervised GitHub coding dispatch (issue #11)

- One foreground invocation holds the normal worker lock through the attempt. It binds/reconciles the daemon, uses the intake lock for fresh authorization, verifies the reviewed default-branch SHA, and claims one batch atomically. No poll-to-queue or automatic dispatch path.
- Trusted host Git uses a bare shallow snapshot and clean configuration. Coding on tmpfs exports one bounded patch; the Docker container is removed before the host constructs a commit in a private index. A second disposable container starts from that commit with network disabled and no credential mounts. It runs only the local operator's selected argv and is removed before publishing.
- Schema v4 stores the publication intent and expected commit in the cancellation transaction boundary. After the fence, host Git creates only the task ref without force; host `gh` opens a draft PR by repository ID and posts bounded status. Remote writes are not a transaction. Read-only reconciliation uses the stored intent to inspect partial or uncertain effects without replay. See [setup and limits](GITHUB.md) and [security](SECURITY.md).

### Future integrations

Worktrees are for Git isolation only. Stronger execution isolation and brokered model authorization remain future work.

Future MCP tools: submit, status, events, steer, cancel; approval separate from submission and restricted to authorized owner. No arbitrary shell or path parameter. Cloudflare ingress only after security review. No automatic merge/deploy.
