# pi-bridge

> **Coordinator development:** [PR #36](https://github.com/rPraml/pi-bridge/pull/36) is a
> work in progress. See the [v2 foreground coordinator and recovery notes](docs/v2-mvp.md).
> The operational instructions below are unchanged. Keep the existing dispatcher
> stopped when evaluating the new foreground coordinator.

**Turn approved GitHub task comments into verified drafts for human review.** pi-bridge is an experimental, self-hosted Java 25 command-line application for Linux. It coordinates [Pi](https://github.com/earendil-works/pi), the coding agent; it is not Pi itself, a GitHub Actions runner, a GitHub login service, or a public SaaS. Status: **0.0.6 development** · [Apache-2.0](LICENSE).

An owner opens an issue and puts the instructions in a comment or [pins the exact issue body](GITHUB.md#pinning-issue-requirements) from that comment. An authorized reviewer can approve the exact comment revision with a qualifying 👍. The bridge can claim one batch, run Pi in a Docker container (a restricted process environment that shares the host kernel), and test the resulting changes in a second container with networking disabled. If verification and publication checks pass, the host opens a **draft pull request (PR)**: a proposed change for people to inspect, not a merge or a deployment.

**For administrators:** GitHub credentials stay on the host. The coding container receives a separate model credential that code inside it can steal. The verifier receives neither credential. Start with local or synthetic work; do not run a live pilot without explicit owner approval of the repository, publication policy, credential exposure, and isolation risks.

## From approval to draft PR

```mermaid
flowchart TD
    GH["GitHub: task comment and approval evidence"]
    subgraph HOST["Trusted Linux host"]
        Q["Check policy, exact batch digest and reviewed base; claim in SQLite"]
        P["Validate bounded patch and construct candidate commit"]
        W["Check publication gates and record write intent"]
    end
    C["Coding container: Pi and tools on reviewed checkout"]
    M["External Codex model provider"]
    V["Separate verifier container: network disabled"]
    D["GitHub: new task branch and draft PR"]
    GH --> Q
    Q --> C
    C -->|Model requests| M
    M -->|Streamed responses| C
    C -->|Candidate patch| P
    P -->|Exact candidate commit| V
    V -->|Tests pass and cleanup confirmed| W
    W -->|Host publishes| D
```

In text: the trusted host checks GitHub approval and local policy, then hands a reviewed checkout to the coding container. Pi talks to the model provider. After coding cleanup, the host validates the patch and constructs a commit. A fresh, offline verifier tests that commit with the operator's chosen command. Only the host can publish through the bridge, and only after successful verification and cleanup. Failed verification does not publish.

Polling alone never starts Pi. In supervised mode the operator reviews the full preview and supplies its exact digest (a fingerprint of the approved batch), the base commit, a trusted image and verifier command, with explicit risk acknowledgement. Automatic dispatch is a separate, default-off foreground loop: it needs standing local risk acceptance, a reviewed execution profile, a repository opt-in with a pinned base, and eligible approvals strictly after activation. In both modes, only an approved comment can supply instructions or adopt a specific issue-body snapshot. An apparently unedited comment by an authorized author can qualify without a reaction; a reaction used for approval must be authorized and strictly later than the revision timestamp. See the [exact rules and timing caveats](GITHUB.md#poll-and-preview).

## Authentication and credentials

```mermaid
flowchart TD
    subgraph H["Trusted host"]
        G["Saved GitHub CLI login"]
        A["Administrator-controlled execution policy"]
        B["pi-bridge"]
        S["Separate, explicitly staged Pi auth file"]
    end
    GH["GitHub: authenticated API and Git operations"]
    R["GitHub: authorized comment revisions"]
    C["Coding container: writable Pi auth copy"]
    M["Codex provider"]
    V["Offline verifier: no credentials"]
    G -->|Host gh and Git only| GH
    A -->|Local execution gate| B
    R -->|Remote task authorization evidence| B
    S -->|Read-only source; copy into temporary memory-backed storage| C
    C -->|Provider authentication and refresh| M
    B -->|Candidate commit, not auth| V
```

In text: the dedicated Linux user's saved `gh` login authenticates host intake and GitHub publication. It is not forwarded to Pi or the verifier. Local risk acceptance and human GitHub approvals answer **whether work may run**; neither is authentication. GitHub dispatch copies an explicitly staged Pi auth file into the coding container. Pi may refresh the writable copy, but changes never write back to the staged file. Provider-side token rotation can still invalidate a saved login. Tools and repository code can read the entire copy and disclose it over the network or in a patch. Stage only a separate, owner-approved, narrowly scoped disposable credential; never stage your normal Pi profile. The [local Docker worker](ARCHITECTURE.md#local-docker-worker-supervised-opt-in) has different credential mounts and is not the GitHub dispatch path.

## How the bridge talks to Pi

RPC (remote procedure call) is the bridge's way of sending commands to the Pi child process. Here it uses one UTF-8 JSON object per line over standard input and output, not a network API. GitHub coding dispatch uses pinned Pi **1.7.0** and its built-in `openai-codex` provider over SSE (Server-Sent Events, an HTTP response stream). The bridge does not call the model API itself.

```mermaid
sequenceDiagram
    participant B as Bridge host
    participant P as Pi in coding container
    participant M as Codex provider
    participant V as Offline verifier
    B->>P: prompt with string request ID
    P-->>B: response with matching ID and command (started)
    Note over B,P: Asynchronous events can arrive before the response
    loop Admitted model requests and local tool work
        Note over P: Budget guard reserves each model POST before send
        P->>M: Codex model request
        M-->>P: SSE response and available usage
        P->>P: Run tools in coding environment as needed
        P-->>B: Asynchronous events, including message_end
    end
    P-->>B: agent_settled
    opt Brief usage sample within deadline
        B->>P: get_session_stats with new request ID
        P-->>B: Matching response if available
    end
    B->>P: Close stdin for shutdown
    Note over B,P: Export patch and remove coding container
    B->>V: Verify host-validated candidate commit
    V-->>B: Test outcome
```

In text: this is the successful `started` path. The bridge matches responses by request ID and command while draining events separately. `message_end` supplies final assistant text; `agent_settled`, not `agent_end`, signals that Pi has finished processing the run. The trusted worker's guard tracks request reservations, time and available token/cost estimates. A usage sample can be missing or incomplete. RPC traffic limits are separate from model budgets; neither a settled event nor usage accounting replaces verification. See [protocol and limits](ARCHITECTURE.md#protocol-and-limits).

## Security model

| Implemented control | What it does |
| --- | --- |
| Default-deny task admission | Checks repo allowlist, revision-bound approvals and exact batch digest; pins the reviewed base SHA. Automatic dispatch additionally requires explicit per-repo opt-in. The operator controls the trusted image and execution settings. |
| Restricted execution | Uses non-root Docker processes, a read-only image, dropped capabilities, no new privileges and CPU, memory, process and temporary-storage limits. Neither dispatch container gets the host Docker socket, host GitHub credentials or the bridge's publication authority. |
| Separate verification | Rejects oversized patches, special-file changes and protected paths such as `.github`. Tests the exact candidate commit in a separate container without network, credentials or a shared writable cache. |
| Durable task and quota state | SQLite records claims and audit history, deduplicates consumed approvals and fences one GitHub execution at a time per queue. Request, time, token and estimated-cost guards limit accidental overruns. Confirmed quota exhaustion (the provider's usage allowance is depleted) can trigger a persistent account-group cooldown. Separate opt-ins permit private checkpoints and continuation of the same authorized task. |
| Host-controlled publication | Checks target identity and base before publication; automatic dispatch and quota continuation also recheck consumed approvals. Records durable publication intent before remote writes. Read-only reconciliation inspects uncertain outcomes without replay. The bridge does not merge, release or deploy. |

**Operator prerequisites:** Use a dedicated Linux identity, trusted local configuration and reviewed image; protect the default branch and require human review. Check existing CI and integrations before allowing branch pushes or draft PRs: they must not expose secrets, deploy or auto-merge. Docker bridge networking is **not** an egress allowlist; enforce firewall/network policy outside the bridge and cap daemon storage and provider spending independently. Keep SQLite private on a local filesystem. If enabling quota continuation, provision private checkpoint storage with hard disk and inode limits and a retention plan. [Scheduled continuation](GITHUB.md#scheduled-quota-availability-23) is separately default-off; no supported metadata-only availability signal was found, and a metered continuation needs separate opt-in.

**Residual risks:** This is not a security boundary against malicious code or a hard billing cap. The coding credential can be exfiltrated; rootful Docker socket access is root-equivalent on the host, and containers share its kernel. Offline tests still execute untrusted repository code and can mislead or fail to exercise the changes. Usage figures can be incomplete or inaccurate. Remote checks and GitHub writes are not atomic: revocation, branch changes or cancellation can race in-flight operations, and remote effects cannot be undone by cancellation. A draft can still trigger existing workflows. Read [SECURITY.md](SECURITY.md) before approving a pilot.

## Modes and safe first step

| Mode | Who starts it | Result |
| --- | --- | --- |
| Local RPC | Local operator with trusted input and executable | Tools-disabled state or prompt RPC, directly or via the local queue. Runs under the caller's OS identity; not a sandbox. No GitHub intake or publication. |
| Supervised GitHub dispatch | Operator approves one exact batch and its execution settings | One coding and verification attempt; host opens a draft PR only on success. |
| Automatic GitHub dispatch | Administrator explicitly enables the foreground loop; current approvals qualify under local policy | Same pipeline, one at a time, for new eligible batches in opted-in repos. Off by default. |

On Linux, with Java 25 and an already built JAR, start by inspecting the CLI. This does not start Pi, use credentials or contact GitHub:

```sh
java -jar target/pi-bridge-0.0.6-SNAPSHOT.jar --help
```

For build instructions, synthetic tests and local queue usage, see [local operations and development](ARCHITECTURE.md#local-operations-and-development). For live dispatch, follow the [GitHub operator runbook](GITHUB.md) only after owner review. An authenticated MCP (Model Context Protocol) server and public ingress are future work, not part of this CLI.

## Further reading

- [GitHub setup, dispatch and recovery](GITHUB.md)
- [Security requirements and trust boundaries](SECURITY.md)
- [Architecture and local operations](ARCHITECTURE.md)
- [Roadmap](ROADMAP.md) and [contributor guidance](AGENTS.md)
