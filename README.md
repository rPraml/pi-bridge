# pi-bridge
A self-hosted Java orchestration service for the Pi coding agent. GitHub issues and MCP clients share one controlled task queue. Security and human approval are core requirements.

Status: **0.0.6 development — local RPC, durable queue, opt-in Docker worker, and default-off GitHub dispatch to verified draft PRs**. Java 25, a Spring Boot 4 Maven build, executable JAR and Linux GraalVM Native Image, with no application context or server. Licensed under [Apache-2.0](LICENSE).

## Build and run

Requires a Java 25 JDK and installed Maven 3.9+. The build uses the published [Baseline 0.1.0](https://github.com/rPraml/baseline/releases/tag/v0.1.0) Spring Boot parent from Maven Central. pi-bridge retains its own Spring Boot BOM version. The CLI and subprocess tests target Linux. Maven tests use Python 3.10+, Git and `prlimit` for synthetic fixtures and do not require Docker, Pi, a model, or credentials.

```sh
mvn -B -ntp clean verify
node --test tests/execution-budget.test.mjs  # Node.js 22+; no model, Pi or credentials
java -jar target/pi-bridge-0.0.6-SNAPSHOT.jar --help
```

With a Java 25 GraalVM JDK (`JAVA_HOME` and `PATH` set; CI uses GraalVM Community 25.0.2), a Linux C toolchain and zlib development headers:

```sh
mvn -B -ntp -Pnative clean verify
./target/pi-bridge --help
python3 -B tests/native-smoke.py target/pi-bridge
bash tests/docker-worker.sh target/pi-bridge
```

The native profile builds a Linux executable without a JVM fallback. CI runs that ELF through the SQLite queue, synthetic Pi subprocess, YAML and mocked GitHub polling and the real Docker integration suite. The native executable needs no JVM flags; use it in place of the JAR invocations below if desired.

Use a **trusted** Pi executable at an absolute path. The child uses a fixed argument list and a fresh temporary home and working directory. It gets a fixed `PATH` (`/usr/bin:/bin`), not your shell's environment. Install Pi with a runtime available on that path or point to a dedicated, trusted launcher that locates its own runtime. A per-user Pi installer that expects your usual `HOME` or `PATH` may not work unchanged.

```sh
# Local state probe; no model invocation.
java -jar target/pi-bridge-0.0.6-SNAPSHOT.jar state /absolute/path/to/pi 10

# One prompt, read as UTF-8 to stdin EOF; requires a dedicated test model configuration.
printf '%s\n' 'Reply with one word.' | \
  PI_BRIDGE_AGENT_DIR=/absolute/path/to/test-agent-config \
  java -jar target/pi-bridge-0.0.6-SNAPSHOT.jar prompt /absolute/path/to/pi 30
```

Run real Pi smoke tests only with explicit owner approval and without production credentials. `PI_BRIDGE_AGENT_DIR` is optional; without it Pi gets an empty configuration directory. If used, point it at a dedicated, trusted test profile, not your normal Pi configuration. Pi can read and modify that directory and may contact the configured model provider. Never put secrets in prompts or treat model text as trusted. Extensions, built-in tools, skills, prompt templates, themes, project context files and session persistence are disabled in the launch arguments.

`state` prints only `isStreaming`. `prompt` prints final assistant text blocks and the stop reason, or `{"status":"handled"}` for a prompt handled without a run. A `length` stop reason means the output may be incomplete. Successful output is one JSON record; failures produce only bridge-owned diagnostics on stderr. Exit codes: `0` success, `1` RPC/process failure, `2` invalid CLI/input, `124` deadline, `130` Java-side interruption (shell signal exit codes may differ).

## Supervised GitHub workflow

See [host `gh` setup, comment approvals, exact-digest preview and dispatch](GITHUB.md). Polling never launches Pi. A foreground operator can approve one batch, one base commit, one trusted image and an offline verifier. The GitHub timeout defaults to one hour per container and can be overridden. [Seed a Maven cache in the trusted image](GITHUB.md#offline-maven-verification) to run Maven offline with a fresh private copy in each container. The bridge runs the coding and verification steps in separate containers, then pushes a new task branch and opens a draft PR from the trusted host. It cannot merge, release or deploy. **Do not enable a real run without explicit owner approval of the repository, model credential exposure and isolation risks.** The separate [automatic dispatch loop](GITHUB.md#automatic-dispatch-006) is off by default and requires both persistent local risk acceptance and explicit per-repository opt-in. The supervised command retains its own invocation-level acknowledgement. For a reviewed task, [opt-in quota suspension and resumption](GITHUB.md#opt-in-quota-suspension-18) can preserve a private workspace and resume the same authorized Pi session after explicit operator confirmation. Quota inspection never starts Pi. The [scheduled quota policy](GITHUB.md#scheduled-quota-availability-23) is also off by default. It can continue already-authorized checkpoints from supervised or automatic dispatch; metered fallback requires separate opt-in.

## Local queue

Use only **trusted local prompts**, a trusted executable, and (if needed) a dedicated test Pi profile. The local commands below are offline except for whatever the configured Pi profile does. They do not ingest GitHub comments, enable coding tools, or expose a server.

```sh
# The parent must exist. Use a private parent you control on a local Linux filesystem.
q="$HOME/pi-bridge-local-queue"
bridge() { java --enable-native-access=ALL-UNNAMED -jar target/pi-bridge-0.0.6-SNAPSHOT.jar "$@"; }

printf '%s\n' 'Reply with one word.' | bridge submit "$q" local-example-1
bridge list "$q"
id=00000000-0000-0000-0000-000000000000  # replace with the UUID from submit or list
bridge status "$q" "$id"
bridge cancel "$q" "$id"
bridge retry "$q" "$id" local-example-retry-1

# Run in a separate terminal (define bridge and q there too). Ctrl-C or SIGTERM to stop.
bridge worker run "$q" /absolute/path/to/pi 30 1
```

- `submit` reads non-blank UTF-8 input to EOF (16 KiB maximum). A key (1–128 ASCII letters, digits, `_ . : -`) is unique within that queue. Repeating the same key with the exact same prompt and retry lineage returns the existing task in its current state. Conflicting reuse fails. `retry` copies the original prompt from a `FAILED`, `CANCELLED` or `INTERRUPTED` task, requires a fresh key, and creates a new UUID with `retryOf`; retrying the same request/key is idempotent. Check for uncertain external effects before retrying.
- Metadata includes the UUID and state. `list` returns up to 100 tasks, newest first; pass the last UUID as the optional third argument to page back. `status` includes the result (only on success) and ordered audit history. Prompts, idempotency keys and raw RPC errors are not printed by the queue. Results may themselves echo prompts or contain untrusted text. These commands return one JSON record on success; operational errors (including key conflict, full queue or a second worker) exit `1`, invalid CLI/input exits `2`.
- `worker run` stays in the foreground. Its timeout defaults to 30 seconds (1–300), concurrency to one (1–8). Each attempt starts a fresh process using the same restricted launcher as direct RPC. If you explicitly set `PI_BRIDGE_AGENT_DIR` at concurrency above one, the attempts share that profile directory; only do so with a configuration safe for concurrent use. The worker does not use per-task executables or settings. SQLite uses JNI; the JVM option above authorizes native access for the packaged app.
- A queued cancellation is final and never launches Pi. A running cancellation is durable and asynchronous: the worker polls and interrupts its attempt, cleans up, and then records `CANCELLED`. If completion committed first, cancellation is a no-op. On a worker restart, abandoned `RUNNING` and `CANCEL_REQUESTED` tasks become `INTERRUPTED`; queued work stays queued. An interrupted task may already have had effects and is never automatically replayed. A hard kill cannot clean up previously launched children; check the environment before retrying.
- Use a dedicated absolute directory on a **local filesystem with SQLite and OS file locking** (not NFS, SMB, or a shared/aliased directory). The bridge creates the final directory at `0700` and files at `0600`, and rejects symbolic links, hard-linked queue files, and incompatible permissions. Keep the path and files stable; do not edit, remove, replace, or alias `worker.lock` or the SQLite files while any bridge process uses them. Ensure the parent is trusted and cannot be renamed or tampered with by other users. This is not an authorization boundary against the same OS identity.
- Prompts, keys, results and audit history are retained in **local plaintext**, including SQLite journals/backups. Do not submit secrets, use secret keys, or send results or the queue to shared logging. There is no automatic expiry, purge or secure deletion. The DB retains at most 1,000 tasks total (including terminal tasks) and up to 256 KiB of serialized result per task. To start another queue, stop every client/worker and use a new private directory; archive or remove old data offline per local policy. Idempotency does not carry over to a new DB.

## Docker worker (supervised, opt-in)

Use this mode for **trusted, locally approved tasks** that need coding tools. The bridge and SQLite stay on the Linux host. This local worker mode adds no service, scheduler, external submissions or automatic Git writes by the bridge. GitHub dispatch uses separate foreground commands. Keep using `worker run` for the original local, tools-disabled mode; use a **separate queue** for Docker.

### Installation and configuration

Run under the dedicated Linux account that already owns the Pi and Git credentials. Use a trusted, local Linux Docker Engine with cgroup CPU, memory, swap and PID limits, and the Docker CLI at `/usr/bin/docker`. Use a dedicated daemon/host where possible. A rootless daemon is preferable in general, but this direct-bind implementation requires a daemon **without rootless or user-namespace remapping**: a non-root UID in rootless Docker maps to a subordinate host UID, which cannot use the existing private files. It does not fall back to container root, relax file permissions, or copy/write back secrets. Access to a rootful Docker socket is root-equivalent on the host; provision it only after owner review. The socket is never mounted into the worker.

Build locally as the dedicated user (use a trusted build and image; review base images and the Pi npm dependency on updates):

```sh
docker build --build-arg WORKER_UID="$(id -u)" --build-arg WORKER_GID="$(id -g)" \
  -t pi-bridge-worker:local worker
```

The image contains Pi 1.7.0, Node.js 24, Git/OpenSSH, Temurin 25 and Maven 3.10. The bridge uses the local image ID resolved at startup and never pulls at task launch. The image UID must be non-root and match the owner of the credential files. Set only the paths you intend to share:

| Option | Meaning |
| --- | --- |
| `PI_BRIDGE_DOCKER_SOCKET` | Local Unix socket, default `/run/docker.sock`. Must stay stable throughout work and recovery. Docker contexts and host Docker settings are not inherited. |
| `PI_BRIDGE_DOCKER_AUTH_FILE` | Required: existing private `auth.json`, ordinarily `$HOME/.pi/agent/auth.json`, mode `0600`. Mounted read/write so Pi can persist refreshes in place. |
| `PI_BRIDGE_DOCKER_SSH_KEY` and `PI_BRIDGE_DOCKER_KNOWN_HOSTS` | Optional pair: existing dedicated SSH private key (mode `0400` or `0600`) and trusted host keys. Mounted read-only. Requires a key usable without a prompt or agent. No `gh`, SSH agent, personal key, SSH config, Git credential helper or HTTPS token is shared. |
| `PI_BRIDGE_DOCKER_MODEL` | Optional built-in Pi model selector, e.g. `provider/model`; does not mount host settings or custom model definitions. |
| `PI_BRIDGE_DOCKER_NETWORK` | `bridge` (default, permits outbound access) or `none` (loopback only; external models/Git will not work). No ports are published. |

Credential paths must be absolute, canonical regular files, without symlinks or extra hard links, in trusted host directories. Keep them and their parent directories stable while the worker is running. Host Pi and any other worker must not use the same auth file concurrently: Pi's temporary lock directory lives in the container, not alongside the host file. The Docker worker runs one attempt at a time. Do not refresh, replace or edit the file from the host while it is mounted. Before using it as host Pi configuration again, validate or restore it from a trusted source: Pi supports command-valued credentials (see [security](SECURITY.md#docker-trust-boundary)).

```sh
export PI_BRIDGE_DOCKER_AUTH_FILE="$HOME/.pi/agent/auth.json"
# Only if this existing key is approved for every task in the queue:
export PI_BRIDGE_DOCKER_SSH_KEY="$HOME/.ssh/id_ed25519"
export PI_BRIDGE_DOCKER_KNOWN_HOSTS="$HOME/.ssh/known_hosts"

q="$HOME/pi-bridge-docker-queue"
bridge() { java --enable-native-access=ALL-UNNAMED -jar target/pi-bridge-0.0.6-SNAPSHOT.jar "$@"; }
printf '%s\n' 'Explain what is in the current working directory.' | bridge submit "$q" supervised-example
bridge worker docker "$q" pi-bridge-worker:local 60
```

The job starts with an empty, disposable `/workspace` and home. No checkout or host repository is mounted. Approved tasks can clone into the workspace using the allowed identity; Git write access depends on that identity's server-side permissions. Set repository permissions narrowly **before running tasks**. The bridge does not authorize repository URLs or prevent Git operations that the supplied identity is allowed to perform; branch protection and peripheral network access are enforced outside the bridge. Workspaces are discarded, not exported. A per-queue Docker volume persists Maven and npm cache data only by convention: code can write arbitrary files there. Do not share that queue/cache across trust scopes, and do not place secrets in it.

### Limits and recovery

Each container uses a private PID namespace, init, a read-only image, no extra capabilities, no new privileges, the daemon's normal security profiles, 2 CPUs, 2 GiB RAM with no additional swap, 128 PIDs and bounded tmpfs (512 MiB workspace, 128 MiB temp, 64 MiB home, 16 MiB Pi runtime, 32 MiB shared memory). Docker logging is disabled; RPC retains the normal output limits. Docker cache volumes have no application-level disk quota; bound and monitor the daemon's data filesystem separately. Docker control commands have a four-second deadline per call; the engine or a stalled OS call can still delay cleanup. Startup errors identify the failed check or Docker command without printing credential paths, values, or raw Docker output. Network bridge is **not** an outbound allowlist. Use host firewall/egress policy as needed; never expose Docker's API over TCP to workers.

- Use the usual `status` and `cancel` commands. Running cancellation, timeout and normal shutdown remove the container (including children) before settling the attempt. Failed removal stops the worker instead of consuming more of the backlog.
- The first Docker worker invocation binds the queue to its canonical socket and engine ID. Restart with the **same queue and daemon**. Under the queue lock the worker removes all containers with that queue's unique label, then marks abandoned attempts `INTERRUPTED` without replaying them. The local worker is refused for a Docker-bound queue. Keep SQLite and its lock on the host; do not clone/restore the queue while either copy might be used.
- After a hard kill, a running container may survive until recovery. If Docker is unavailable, no new task can start; restore the original daemon and restart the worker. If permanently retiring or repairing a queue, stop its worker and confirm removal on the old daemon first. The `scope` in the private `docker_worker` table identifies the exact `dev.praml.pi-bridge.queue=<scope>` label and `pibridge-cache-<scope>` volume. Check only resources in that scope. Remove the volume manually when the queue is offline and you no longer need its cache. Check for external effects and stale credentials before retrying.
- A task with shell access can read the mounted secrets, modify Pi auth, exfiltrate over the network or poison the cache. Read-only does not mean non-disclosable. Do **not** use this mode for untrusted issues, arbitrary code, personal or broader-than-approved credentials, or unattended operation. See [security](SECURITY.md) for trust boundaries.

### Test on a disposable Docker daemon

After `mvn -B -ntp clean verify`, run `bash tests/docker-worker.sh` (or pass `target/pi-bridge` after the native build) (requires Docker access, `jq`, `python3`, and `ssh-keygen`). The suite builds the actual worker, probes real Pi RPC startup without a model call, and uses generated SSH keys, a synthetic refresh through Pi's auth storage, and a local test SSH server. It exercises mount and network boundaries, denied repo/key/host cases, cache/workspace lifetimes, resource flags, cancellation, deadline and hard-kill recovery. The same suite runs supervised and automatic GitHub dispatch with real Docker containers and a local fixture Git remote: it checks exact digest and base, isolation, offline Maven seed integrity, bounded local verifier diagnostics and timeout, blocked paths, cancellation, branch collisions, and read-only reconciliation after uncertain writes. The automatic cases also cover opt-in, restart/deduplication and revocation. Neither suite uses real provider/GitHub credentials or publishes images.

## Protocol and limits

Verified against installed `pi --version` **1.7.0** using its CLI help, bundled `docs/rpc.md`, `docs/rpc-commands.md`, `docs/json.md` and `dist/modes/rpc/rpc-mode.js`. An owner-approved smoke test ran the installed Pi against a loopback streaming model stub with a dummy key and a temporary profile. It checked state and prompt responses, event settlement, graceful exit, and process and workspace cleanup after a timeout. No external model provider or production credentials were used. `get_state` and `prompt` use LF-terminated UTF-8 JSON objects and string request IDs. The bridge checks both the response ID and command; events can arrive before responses. A prompt acknowledged as `started` waits for `agent_settled`, not `agent_end`. Final text comes from `message_end`. `queued` is rejected because this CLI starts a fresh session for each invocation. Other progress records are drained but not retained or displayed.

- Up to 16 KiB of prompt input, 8 pending requests internally, and 256 KiB per outgoing RPC request, response or settlement record. Assistant messages retain only the stop reason and projected text (up to 256 KiB of escaped JSON text); thinking, tool arguments and other fields do not count toward that text limit. Stdout is validated incrementally; advisory bodies are not materialized. Each wire record has a 32 MiB cap, nesting depth 64, at most 262,144 JSON tokens and 256-character property names. There is no lifetime stdout or stderr byte cap; wire volume is not a model-budget signal. Child stderr is drained and discarded; raw RPC errors, provider text and unrelated response data are not logged.
- GitHub coding dispatch reports a fixed-size local summary of processed bytes, record count and largest frame. When Pi settles and supports `get_session_stats`, the bridge samples it once within the existing deadline. Only allowlisted numeric usage counts, estimated cost and context size are retained. The successful queue result includes `codingRpc`; failures record a specific reason and report any available summary to local stderr. Counters on failure may be incomplete. [Supervised dispatch budgets](GITHUB.md#execution-budgets-17) additionally track pre-send reservations, final usage and watchdog stops; failure checkpoints are available only via explicit local status. Missing usage is unknown, and estimated cost is not a billing report. No coding diagnostics or stats are posted to GitHub.
- The RPC deadline defaults to 30 seconds (range 1–300), starting after process launch. It covers pipe I/O, responses, settlement and normal shutdown, not reading CLI stdin or OS cleanup. Successful exchanges close Pi's stdin and allow at most one second for orderly exit within the deadline. Interrupts (including normal JVM shutdown on Ctrl-C/SIGTERM) and failures trigger bounded, best-effort termination of Pi and observed descendants. This is not resumable and does not use RPC `abort` or drain queued work.
- Direct RPC and `worker run` are **not a sandbox**. Their child runs under the caller's OS identity. Filesystem and network access are not contained, and detached or racing descendants may escape cleanup. Process handles still reporting observed descendants alive after the bounded wait are reported by PID on stderr; this is not complete process-tree detection. The RPC and cleanup deadlines cannot bound a stalled OS call. Do not use untrusted executables, profiles or external issue text in local mode. GitHub intake is a separate supervised path; MCP and production exposure are not included.

See [architecture](ARCHITECTURE.md), [security](SECURITY.md), [roadmap](ROADMAP.md) and [agent instructions](AGENTS.md). Independent of Sortghost; initially private.
