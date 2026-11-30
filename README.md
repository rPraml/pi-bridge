# pi-bridge
A self-hosted Java orchestration service for the Pi coding agent. GitHub issues and MCP clients share one controlled task queue. Security and human approval are core requirements.

Status: **0.0.1 local RPC proof of concept**. Java 25, a Spring Boot 4 Maven build and executable JAR, and no application context or server. Licensed under [Apache-2.0](LICENSE).

## Build and run

Requires a Java 25 JDK and installed Maven 3.9+. The build uses the published [Baseline 0.1.0](https://github.com/rPraml/baseline/releases/tag/v0.1.0) Spring Boot parent from Maven Central. pi-bridge retains its own Spring Boot BOM version. The CLI and subprocess tests target Linux; the tests do not require Pi, a model, or credentials.

```sh
mvn -B -ntp clean verify
java -jar target/pi-bridge-0.0.1.jar --help
```

Use a **trusted** Pi executable at an absolute path. The child uses a fixed argument list and a fresh temporary home and working directory. It gets a fixed `PATH` (`/usr/bin:/bin`), not your shell's environment. Install Pi with a runtime available on that path or point to a dedicated, trusted launcher that locates its own runtime. A per-user Pi installer that expects your usual `HOME` or `PATH` may not work unchanged.

```sh
# Local state probe; no model invocation.
java -jar target/pi-bridge-0.0.1.jar state /absolute/path/to/pi 10

# One prompt, read as UTF-8 to stdin EOF; requires a dedicated test model configuration.
printf '%s\n' 'Reply with one word.' | \
  PI_BRIDGE_AGENT_DIR=/absolute/path/to/test-agent-config \
  java -jar target/pi-bridge-0.0.1.jar prompt /absolute/path/to/pi 30
```

Run real Pi smoke tests only with explicit owner approval and without production credentials. `PI_BRIDGE_AGENT_DIR` is optional; without it Pi gets an empty configuration directory. If used, point it at a dedicated, trusted test profile, not your normal Pi configuration. Pi can read and modify that directory and may contact the configured model provider. Never put secrets in prompts or treat model text as trusted. Extensions, built-in tools, skills, prompt templates, themes, project context files and session persistence are disabled in the launch arguments.

`state` prints only `isStreaming`. `prompt` prints final assistant text blocks and the stop reason, or `{"status":"handled"}` for a prompt handled without a run. A `length` stop reason means the output may be incomplete. Successful output is one JSON record; failures produce only bridge-owned diagnostics on stderr. Exit codes: `0` success, `1` RPC/process failure, `2` invalid CLI/input, `124` deadline, `130` Java-side interruption (shell signal exit codes may differ).

## Protocol and limits

Verified against installed `pi --version` **1.7.0** using its CLI help, bundled `docs/rpc.md`, `docs/rpc-commands.md`, `docs/json.md` and `dist/modes/rpc/rpc-mode.js`. An owner-approved smoke test ran the installed Pi against a loopback streaming model stub with a dummy key and a temporary profile. It checked state and prompt responses, event settlement, graceful exit, and process and workspace cleanup after a timeout. No external model provider or production credentials were used. `get_state` and `prompt` use LF-terminated UTF-8 JSON objects and string request IDs. The bridge checks both the response ID and command; events can arrive before responses. A prompt acknowledged as `started` waits for `agent_settled`, not `agent_end`. Final text comes from `message_end`. `queued` is rejected because this CLI starts a fresh session for each invocation. Other progress records are drained but not retained or displayed.

- Up to 16 KiB of prompt input, 8 pending requests internally, 256 KiB per stdout record, 8 MiB total stdout and 1 MiB total stderr per child. Child stderr is drained and discarded; its contents, raw RPC errors and unrelated response data are not logged.
- The RPC deadline defaults to 30 seconds (range 1–300), starting after process launch. It covers pipe I/O, responses, settlement and normal shutdown, not reading CLI stdin or OS cleanup. Successful exchanges close Pi's stdin and allow at most one second for orderly exit within the deadline. Interrupts (including normal JVM shutdown on Ctrl-C/SIGTERM) and failures trigger bounded, best-effort termination of Pi and observed descendants. This is not resumable and does not use RPC `abort` or drain queued work.
- This is **not a sandbox**. The child runs under the caller's OS identity. Filesystem and network access are not contained, and detached descendants may escape cleanup. Do not use untrusted executables, profiles or external issue text. No GitHub worker, database, remote MCP, or production exposure is included.

See [architecture](ARCHITECTURE.md), [security](SECURITY.md), [roadmap](ROADMAP.md) and [agent instructions](AGENTS.md). Independent of Sortghost; initially private.
