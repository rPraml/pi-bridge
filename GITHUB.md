# GitHub issue and PR comment intake

`github poll` collects **comments**, not jobs a normal worker can claim. It never schedules Pi. `github run` is the supervised, single-batch command. Version 0.0.6 adds a separate, [default-off automatic dispatch loop](#automatic-dispatch-006). **Do not enable it without explicit owner approval of each repository, its publication policy, and the credential and Docker network risks below.**

## Host authentication and access

- Run as a dedicated Linux user with its existing saved GitHub.com login in `gh`. No new credentials, App, OAuth flow, or token file configuration are required. The bridge doesn't log in, change scopes, or read or extract the token. To confirm that the saved login (not an ambient token) is usable, run the check below as that user and verify the expected numeric ID.
- The bridge calls `gh api` at `/usr/bin/gh` (tested protocol: gh 2.46 and its `--include` format). If installed elsewhere, the local operator may set `PI_BRIDGE_GH` to an absolute path to the trusted executable. Do not select it from repository data or writable directories. The child uses the account's default saved login/configuration, with only the trusted host session bus settings retained for a credential store, if present. Token environment variables, host and config overrides, SSH agents, proxy overrides and the repository working directory aren't inherited. The request destination is fixed to GitHub.com; the bridge validates pagination links and never gives gh an absolute URL from a response. gh itself handles HTTPS and its normal redirect policy.
- The existing login needs visibility of each allowlisted repository and its issues, pull request comments and reactions; it needs permission to add status reactions if desired. Configured teams additionally require team and active-membership visibility in **their own organizations**, even for other owners' repositories. The current login's grants, organization SSO and team visibility apply. Missing or uncertain required read data blocks observation/approval; status writes are best-effort. Don't grant more access merely to work around an inaccessible scope. The allowlist restricts the bridge, not what a stolen host login could do.
- The authenticated account is resolved via `/user`, excluded from both authorship and reaction approval, and pinned by ID to the queue. Do not switch logins during operation. Treat account, gh executable/configuration, keyring and local config as trusted host inputs. Do not mount the gh config, token/keyring paths, runtime/session-bus sockets or host home into workers, and do not point credential mount options to any such file.

```sh
env -i HOME="$HOME" PATH=/usr/bin:/bin GH_PROMPT_DISABLED=1 \
  /usr/bin/gh api --hostname github.com user --jq '{id,login}'
```

If the saved login is in a desktop credential store, retain its existing `DBUS_SESSION_BUS_ADDRESS` and `XDG_RUNTIME_DIR` in that check, as the bridge does. Use the same executable path as the bridge. Do not print the token or refresh credentials as part of this check.

## Configuration

Use a trusted local YAML file and a dedicated private local queue directory as described in the [queue requirements](ARCHITECTURE.md#local-queue). Example (all placeholders):

```yaml
exclude-users: [dedicated-worker-account]
github:
  github-a:
    repositories: [owner-a/example, owner-b/second]
    authorization:
      users: [alice]
      teams: [owner-c/reviewers]
    poll-interval: 15s
    debounce: 60s
  github-b:
    repositories: [owner-d/another]
    authorization:
      users: [bob]
    debounce: 0s
```

Section names are arbitrary. A section's users **or** active team members can approve in every repository in the section, regardless of organization; they cannot approve in other sections unless authorized there too. The current gh account is always denied; set exclusions for any other bridge/worker identities that GitHub presents as regular users. Bots, deleted/non-user actors, and comments marked as posted via an App are never instructions. GitHub can present delegated or automated activity as `User`; the bridge cannot prove a person clicked a reaction. Use dedicated, non-allowlisted automation identities and protect the human accounts.

`poll-interval` defaults to 15 seconds and must be positive. `debounce` defaults to 60 seconds and can be zero. Both accept Spring Boot duration syntax (e.g. `500ms`, `15s`, `PT1M`, or bare milliseconds), capped at one hour. Unknown/duplicate keys and duplicate repositories are rejected, including case variants and aliases resolving to the same numeric ID; use canonical slugs. Names are resolved through the API and IDs are pinned in the queue. Name reuse resolving to a different repository, user or team is rejected, not silently rebound. Review deliberate identity changes offline; don't edit a live DB. Use fully qualified `org/team` slugs. Restart the poller after editing configuration. To migrate the earlier App prototype, remove the retired `app-id` and `private-key` keys (unknown fields are rejected). Keep the existing SQLite database to preserve baselines, evidence and deduplication.

## Poll and preview

```sh
bridge() { ./target/pi-bridge "$@"; }
config=/absolute/private/path/github.yaml
queue=/absolute/private/path/github-queue

# Take a baseline or perform one poll; no Pi process is started.
bridge github poll "$config" "$queue" --once
# Or run just the poller in the foreground until Ctrl-C.
bridge github poll "$config" "$queue"

# Review the entire JSON prompt and its digest, including all comments and source IDs.
bridge github preview "$config" "$queue" owner-a/example 42

```

- Only open issues and open PRs are in scope. This includes conversation comments on either and inline PR review comments (`/pulls/.../comments`). Only approved comments supply instructions, optionally adopting an [exact issue body](#pinning-issue-requirements). PR bodies, other comments and review summaries are not instruction sources. Text is sent as JSON data with source IDs; text can still inject instructions into a model. The bridge doesn't write assistant messages, build logs, or raw errors to GitHub. A published commit contains model-generated changes, not a sanitized report.
- An apparently unedited comment by an authorized human author is implicitly approved. For all other comments, including edits that REST cannot attribute to the original author, a qualifying `+1` must be from a currently authorized human and strictly later than `updated_at`. A same-second reaction does not count. The first successful poll for a repository records GitHub's HTTP `Date` and collects nothing; only new revisions or fresh approvals strictly after that cutoff can qualify later. For example, an old comment may qualify if reviewed and reacted to after the baseline. This also applies after restarting; don't delete the DB to fix a problem.
- The poller re-scans (within bounds) rather than trusting a high-water cursor that would hide deleted approvals or new reactions on old comments. It persists the baseline, observed approved text and hash, evidence (actor, reaction and timestamp), dedup ledger, and each thread's deadline. A newly approved revision resets the deadline; extra reactions on that revision don't. One batch contains only eligible revisions, oldest revision first, with stable tie-breaking. Preview fetches current comments, reactions and authorization and removes no-longer-approved revisions. Dispatch revalidates again and refuses a stale or mismatched digest. An inaccessible or malformed response never authorizes a batch. Preview can discover new approvals and restart the debounce. Concurrent poll/preview may hold the GitHub lock for a bounded scan or return a busy error; retry later. The poller can collect new revisions while a supervised task runs.
- Dispatch requires a matching digest and a due deadline; consumption and the shared queue claim are atomic. Normal workers cannot claim GitHub tasks, and local `retry` cannot copy one to the local backlog. Consumed revisions never replay, including after cancellation, failed tests or an uncertain launch.
- The poller posts best-effort `eyes` on observed approval, `rocket` on a GitHub queue claim, and `hooray` or `confused` on settlement (the last three apply to tasks already handed off, not previews). These are historical hints; they can lag, remain after edits, or be absent. Status writes are idempotent and do not approve anything. The queue is authoritative. The bridge logs diagnostics without remote response bodies, credentials or prompt text; preview and local task results explicitly expose untrusted text, so keep them private.

### Pinning issue requirements

Put the complete implementation request in an approved comment, or reference the body of the **same issue** by starting an approved comment with a line of the form `Issue-body-sha256: <64 lowercase hex characters>`. The rest of the comment may include implementation directions. This works for both supervised and automatic runs; it does not apply to PR bodies. A bare approval, issue number, or “implement the issue” does not adopt a body. Creating or editing the issue does not approve any work.

For example, fetch the body and print its exact UTF-8 SHA-256 without normalizing newlines or adding a trailing newline:

```sh
gh api repos/owner-a/example/issues/42 | python3 -c 'import hashlib,json,sys; b=json.load(sys.stdin)["body"]; print(b); print("Issue-body-sha256:",hashlib.sha256(b.encode("utf-8")).hexdigest())'
```

Review that **same snapshot** and its hash before posting or approving the comment. The preview digest binds the literal pin via the comment revision; preview shows the pin, not the issue body. Before the first coding prompt the host reads the issue by repository ID, checks the pin and includes the exact body in the prompt as `approvedIssueBody`. Conflicting or malformed pins, a missing or changed body, or a combined JSON payload larger than 16 KiB stop the task rather than falling back to unapproved requirements. A quota continuation retains the original assignment in its checkpoint; it does not reload the issue body. Neither the pin nor the body's contents can change the locally authorized repository, tools, credentials, verification or publication.

## Limits and residual risks

- REST supplies timestamps with second-level resolution and no atomic snapshot of comment, editor, reaction, or membership. The bridge compares exact text after fetching approval during dispatch, but cannot prove what a human saw, whether an edit happened in the creation second, or that a reaction/membership didn't change immediately afterwards. Pagination can move under concurrent changes. Where observed data is contradictory, the bridge refuses dispatch and requires a fresh preview. Revocation after launch does not cancel an in-progress model call. Automatic dispatch checks the consumed approval again before publication.
- This is a bounded small-repository poller, not a bulk importer. A listing is capped at 20 pages and 16 MiB and a scan at 500 human comment candidates. Catalog resolution and each repository or dispatch scan have a 30-second monotonic API deadline; status writes have a separate 10-second budget. Limit failures fail closed. Foreground polling backs off for errors (at least 30 seconds and respects GitHub's supplied rate-limit retry time); a shared gh authentication failure or inaccessible allowlist entry can pause other sections. Schedule a reasonable interval for the host login's rate limit. A combined prompt must fit the normal 16 KiB queue input budget; the bridge does not silently truncate or split it. Update approved instructions or divide scope across threads. Snapshots and audit are local plaintext; retention is bounded, not automatically pruned. If storage is full, stop and arrange owner-reviewed offline archival rather than bypassing deduplication.
- Local Pi subprocesses get a clean environment and temporary home, but a program under the same OS identity can still read host files that account owns. Do not copy approved GitHub prompts into the local queue to work around this gate.

## Supervised Docker dispatch (0.0.5)

See the [successful Baseline pilot](docs/supervised-dispatch-pilot.md) for a reference procedure and the [#15 incident report](docs/dispatch-15-output-incident.md) for the later RPC output-limit failure. The Baseline pilot's risk acceptance does not carry over to another run.

Use a **dedicated GitHub queue**, the dedicated Linux account, its saved host `gh` login and a trusted, locally built [worker image](ARCHITECTURE.md#installation-and-configuration). The host uses `/usr/bin/git` and `/usr/bin/prlimit`; `PI_BRIDGE_GIT` can select an absolute path to a different trusted Git executable. Host Git uses the fixed canonical GitHub.com HTTPS remote (no redirects), with the saved `gh` login through `gh auth git-credential`. No token is copied out or passed as an argument. The account needs push access to the task-branch namespace and permission to create a PR and post a thread comment. Don't change logins, repository ownership/names or Docker socket/bind paths during a run.

**Credential approval required:** Set `PI_BRIDGE_GITHUB_AUTH_FILE` only to a separate, owner-approved, short-lived `auth.json` (absolute canonical path, regular single-link file, UID of the worker image, mode `0400` or `0600`). Do not use the normal host Pi auth path. The file is bound read-only and copied to writable container tmpfs for Pi. The model's tools and repository code can still read, steal or publish its **entire contents** (including access/refresh tokens for every included provider), use the account and incur costs. Refresh can rotate a shared token or invalidate the host login even though no bytes are written back; the refreshed copy is lost on exit. There is no credential broker, filtering of secrets from the patch or automatic rotation. Prefer a disposable provider credential with minimal grants, expiry and budget. Reusing the existing dedicated Pi login, even via a copy, needs **separate explicit owner acceptance** of these risks before running. See the [installation-specific standing owner decision](SECURITY.md#standing-owner-decision-for-this-installation); it does not change this version's invocation-level acknowledgement or apply to other installations. The bridge never mounts GitHub credentials, SSH/agent state, the Docker socket, the host home or the queue. Git SSH mount settings are rejected for GitHub dispatch.

**Before approving a pilot:** Review and bound worker egress (Docker bridge alone does not isolate the host or LAN), cap daemon disk and provider spending, keep the host and Docker/Git patched, and verify that the target repository's workflows and integrations cannot deploy, leak CI secrets or act with privileged tokens on pushes to `pi-bridge/**` and generated draft PRs. Protect the default branch and require human review. Draft PRs and protected paths alone do not sandbox existing GitHub Actions. Run only on a trusted, owner-approved repository, not a public submission service.

After approval, review the full preview and current default-branch SHA, and select the image and verifier argument vector yourself. The verifier command is not derived from comments or model output. The verifier has no network, auth or persistent writable cache. For Maven, [prepare a dependency seed](#offline-maven-verification) and select the seeded image.

```sh
# Use actual validated values for digest and base. Set the acknowledgement per invocation, not globally.
PI_BRIDGE_GITHUB_ACCEPT_RISK=owner-approved \
PI_BRIDGE_GITHUB_AUTH_FILE=/private/disposable/auth.json \
PI_BRIDGE_DOCKER_MODEL=openai-codex/YOUR_REVIEWED_MODEL \
  bridge github run "$config" "$queue" owner-a/example 42 "$digest" "$base" \
    pi-bridge-worker:local '["./scripts/verify-offline"]'
# On a verifier failure, opt in to viewing potentially sensitive local output:
bridge status "$queue" "$task_id" --verification-output
# After a lost publication response or unexpected shutdown, inspect remote effects:
bridge github reconcile "$config" "$queue" "$task_id"
```

- The exact digest authorizes the current comment batch; the separate full 40-hex SHA pins the current default branch. The command accepts default branch names with ASCII letters, digits, dot, underscore and hyphen (no slash), and always targets that branch, including when a source thread is a PR. It does not check out a contributor branch or fork. The test argument is a JSON array of 1–16 strings (up to 1,024 characters encoded), executed as argv in the verifier, not interpolated into a shell. Review tests independently: a green exit status does not prove that the patch is correct or that a repository-provided test actually exercised it.
- Under the existing worker lock the bridge verifies the bound Docker engine/socket, removes scoped orphans and recovers abandoned claims. The GitHub lock covers revalidation and the atomic claim; it is released before coding. The command doesn't consume the regular backlog, fall back to local Pi, or dispatch a second batch. The poller may still collect later revisions.
- Host Git shallow-fetches the reviewed branch into a private **bare** scratch repository and never checks out or executes its code. Pi operates in disposable tmpfs on a checkout of the reviewed commit. The only writable host binds are a pre-created patch file and its small budget ledger. After the coding container is removed the host checks the bounded patch, applies it to a private Git index and constructs one commit. No changes, more than 128 changed paths, a patch larger than 1 MiB, special files, unsupported paths, or changes to `.github`, `.git`, `.gitmodules` or `.gitattributes` are refused. A new container checks out that exact commit and runs the operator's tests with no network or credentials. Both containers use bounded resources and independent deadlines (see below). Bounded Docker control, Git, API and cleanup steps take additional time. The longer timeout does not change cancellation or the local worker/RPC limits. No submodule initialization or Git LFS support. Git and Docker also cap individual files at 64 MiB in dispatch; cap the host/daemon filesystems separately. A hard kill can leave scratch source/patch files (private `/tmp/pi-bridge-*` directories) as well as a scoped orphan container; confirm removal before cleaning abandoned scratch offline.
- Missing or conflicting pinned requirements, or a settled Pi reply of exactly `NEEDS_CLARIFICATION`, produce a terminal `FAILED` task with audit reason `NEEDS_CLARIFICATION`. No candidate, verification or publication is attempted, and the same approval is not retried. Review the requirements before submitting a fresh approved comment. The model's assessment of ambiguity is best effort; other empty exports are not interpreted as clarification.
- A patch rejection is recorded as a fixed local `GITHUB_PATCH_*` reason in the task audit and dispatch log, without patch bytes, paths, or Git stderr. `EMPTY` means the export was zero bytes; `NO_CHANGES` means the applied index still matches the reviewed base. `APPLY_FAILED` means the host apply step failed; the code alone does not distinguish malformed input, a diff that does not apply to the base, or another error during that command. Path, size and other candidate Git failures have separate reasons. No patch rejection starts verification or publication.
- Publication starts only after successful verification and cleanup of both containers. Cancellation and the durable publication intent race in SQLite: if cancellation wins, there is no push. Once `GITHUB_PUBLICATION_STARTED` appears in the audit, cancel is a no-op; interruption can leave partial effects. The host checks repository ID/name, login, thread and unchanged default-branch SHA, and pushes only a new `pi-bridge/task-<UUID>` branch with no force, tags or submodule push. A trusted pre-push check requires the remote old object ID to be zero, and Git checks that expectation when creating the ref. Branch transport is slug-addressed, not ID-addressed: a concurrent rename/reassignment or login change at the Git boundary is not atomic with the REST checks. A moved default branch or closed thread can also race PR creation. No merge, release, or deployment is invoked by the bridge.
- The host validates the published SHA and opens a same-repository draft PR by numeric repository ID. It posts a short bridge-owned link on the source thread after confirming the PR. A notification missing or not confirmed does not make an otherwise confirmed PR fail. `status` contains the result and audit; the task ID is printed as soon as the claim is made. The poller's reactions apply as described above.
- When a verifier failure settles in the queue, it retains up to the **last 64 KiB** of combined attached stdout and stderr. On timeout it retains the portion drained before the deadline. Nothing is retained on success or cancellation. Use `status --verification-output` as shown above to see the JSON `verificationOutput` field (UTF-8 with replacement for invalid bytes; null if no output was captured). The raw bytes are private SQLite plaintext, subject to normal queue retention. They are never automatically included in terminal logs, ordinary status, a commit, a PR, a thread comment or remote reconciliation. Treat them as untrusted and potentially sensitive; don't render them as raw terminal control sequences or forward them to shared logs.
- `github reconcile` compares the recorded repository/login and expected commit to current remote branch, PR and notification state. It is **read-only**, safe to repeat and works without the dispatch acknowledgement. It never pushes, completes a missing write, replays a claim, edits a PR or resets a branch. A failed/interrupted task may already have a branch or PR. If anything is missing or inconsistent, inspect the effects as the operator and resolve them manually; don't start a duplicate task. Reconciliation is a current view, not historical proof (refs, PRs and comments can be changed or deleted).

## Automatic dispatch (0.0.6)

Use a trusted local configuration **outside the checkout and all worker-writable paths**. The absolute path must be normalized, have no symlinks, and name a regular single-link file. The file and its parents must be owned by root or the bridge account, with no group/other writes (root-owned sticky directories such as `/tmp` are allowed as parents). This does not isolate against the same host UID. Keep the service environment, queue, `gh`, Git, Docker and credentials under local administrator control. Do not grant the worker or a repository author access to any of them.

Add the following to the normal intake YAML, after reviewing the [credential, egress and publication prerequisites](#supervised-docker-dispatch-005). This example is disabled; use a separate config and synthetic backend for tests. The two `automatic-dispatch` keys have different scopes:

```yaml
# Separate installation decision. Only the exact value owner-approved enables this gate.
automatic-dispatch-risk-acceptance: disabled
automatic-dispatch:
  image: pi-bridge-worker:reviewed-local
  model: openai-codex/YOUR_REVIEWED_MODEL
  verification-argv: [mvn, '-o', '-B', '-ntp', verify]
  timeout-seconds: 3600
github:
  project:
    repositories: [owner/example, owner/manual-only]
    authorization: {users: [reviewer]}
    poll-interval: 15s
    debounce: 60s
    automatic-dispatch:
      owner/example: '0123456789abcdef0123456789abcdef01234567' # replace with the reviewed default-branch SHA
```

- **Three separate gates:** the local risk acceptance must be present and valid, the repository must be opted in explicitly with a reviewed base SHA, and each dispatched comment revision must have current authorization. Risk acceptance covers the selected staged model credential and the configured Docker network, including credential exfiltration, charges, refresh rotation and possible access to the host/LAN. It is not approval for any task. Missing, invalid or disabled acceptance prevents automatic intake from dispatching. `PI_BRIDGE_GITHUB_ACCEPT_RISK=owner-approved` is used by supervised `run`/`resume` and by the separate quota fallback; it cannot enable this loop, and the persistent setting cannot enable those commands.
- The profile in this file selects the local image, explicit model, verifier argv and timeout. The image is resolved to a local immutable ID at startup; select a reviewed image containing the desired offline seed (if any). There is no host seed bind or worker-writable shared cache. The model environment override is ignored. The timeout defaults to 3,600 seconds (1–7,200); trusted launch-time budget settings may tighten but not exceed it, apart from the existing short coding cleanup/attach grace. No comments, model output, or repository paths select these settings. Auth staging and the Docker network/socket are selected by the trusted launch environment, not this YAML or GitHub.
- For each opted-in repository the first successful activation records a cutoff from GitHub's HTTP `Date`. Only currently selected approvals **strictly after** that cutoff can enter an automatic batch. Older pending approvals remain available to supervised preview/run. A fresh approval of an old, unconsumed revision may qualify under the usual reaction rules. A restart of the same scope preserves the cutoff, debounce and deduplication. A changed YAML, resolved image, staged credential file or Docker endpoint/settings starts a new cutoff. A moved default branch is never silently adopted: the stale repository cannot consume new approvals and logs an actionable diagnostic without holding up other repositories. After a merge, stop the loop, review the new default-branch SHA, update the local pin and restart. Wait for activation, then obtain fresh approvals; pending approvals predating the new cutoff remain manual-only. The cutoff is scoped to the entire YAML, so a pin edit resets automatic admission cutoffs for the other opted-in repositories too. Repository rename/identity or host login changes are not silently accepted.
- The loop polls only opted-in repositories, using their normal poll intervals and debounce. The normal allowlist catalog is still resolved and pinned by ID. It re-fetches the exact ready digest before atomically consuming revisions; the same GitHub queue and its worker lock fence other automatic or supervised workers. There is one attempt at a time and no background polling during execution. After execution it checks for newer work. API/scan errors back off, at least 30 seconds or longer when directed by GitHub. Busy locks and bounded scans can delay dispatch; don't run a redundant poller alongside the loop for the same repositories. Manual-only repositories can still be polled or previewed separately. The loop never picks up local backlog or replays an old claim; only the separate quota policy can continue its sealed suspended tasks.
- The host revalidates the consumed approvals, repository, login and pinned base before coding and publication; it checks again before opening the draft PR. Coding, patch restrictions, isolated offline verification, the publication fence and host-only writes are the same as in supervised dispatch. The loop emits one local JSON result per settled attempt; use `status` for audit and failure details.
- **Account quota:** automatic dispatch requires a private installation quota registry and the administrator-assigned account group. Use the same group, registry and queue for every quota-aware dispatch sharing that account. The claim transaction leaves fresh approvals pending during the group's persisted cooldown. By default a confirmed Codex quota rejection ends an automatic task without publication and records a cooldown of at least 15 minutes (or the later provider deadline) for the group. With [separate opt-in and private checkpoint storage](#scheduled-quota-availability-23), the same loop can suspend and later continue its own tasks. Expiry alone never proves capacity. Budgets are per task, not account-wide spend caps. Neither path replays failed automatic dispatch tasks (including the failed #15 task).
- **Revocation and shutdown:** set the on-disk acceptance to `disabled`, remove an opt-in, or stop the foreground process with Ctrl-C/SIGTERM. A running loop rereads the file while idle (within five seconds between scans) and at claim/launch/publication gates; a detected edit or loss of trust stops it instead of adopting new settings. Use cancellation or a signal to promptly interrupt active coding/verification; local revocation alone is not a continuous remote or container kill switch. If revoking while stopped, leave it disabled; to re-enable with a fresh cutoff, make a distinct reviewed config revision (e.g. update a YAML comment). Revocation cannot undo a write already in flight, and multi-call GitHub/Git checks are not atomic with remote changes.
- A hard stop can leave a scoped orphan container or uncertain publication. Restart against the same queue and daemon to remove orphans and recover abandoned claims, not to replay them. If Docker removal cannot be confirmed or push/PR outcome is uncertain, the loop stops. Inspect the task ID using `status` and use **read-only** `github reconcile` for remote effects before restarting. No missing write is retried, including a notification after a confirmed PR. Keep the same database and don't reapprove merely to replay an uncertain effect.

After the owner has reviewed and explicitly accepted these risks, launch with the approved staged auth file and the account's quota registration (use the [same private registry and queue as supervised quota-aware dispatch](#opt-in-quota-suspension-18)):

```sh
export PI_BRIDGE_QUOTA_REGISTRY=/absolute/private/installation-quota-registry  # pre-create as 0700
export PI_BRIDGE_QUOTA_GROUP=codex-team-budget                               # administrator label, not a credential
bridge github dispatch /absolute/private/path/github.yaml /absolute/private/path/github-queue
```

## Execution budgets (#17)

Rebuild the trusted worker image for this version; an older image has no budgeted coding entrypoint. **Supervised GitHub coding supports only Pi 1.7.0's built-in `openai-codex` provider over SSE**, without WebSocket fallback or redirects. Unreviewed transports fail closed before model dispatch. Local RPC and `worker docker` retain their existing deadlines; they do not have these model budgets. Without the opt-in below, dispatch remains one-shot and does not probe quota.

Set `PI_BRIDGE_CODING_BUDGET` to a JSON object overriding any of these positive limits. It is local operator configuration, never issue input.

| Key | Default | Enforcement |
| --- | ---: | --- |
| `activeSeconds` | 3,600 | Monotonic time in the coding Pi process, including tools and provider I/O. |
| `requests` | 200 | All model POST reservations, including failed attempts and summaries. No extra send at the limit. |
| `uncachedTokens` | 1,500,000 | Observed uncached input plus output (includes reasoning where reported as output). |
| `cachedTokens` | 25,000,000 | Observed cache reads plus writes; reported separately from input/output. |
| `cost` | 50 | Pi's observed cumulative estimated USD, not a billing report. |
| `contextReserve` | 16,384 | Context tokens reserved for headroom using Pi's compaction and context estimate; summaries can use the full estimated window. |
| `compactions` | 8 | Total summary POST reservations; includes failed summary sends. |
| `repairs` | 10 | Consecutive completed tool batches in which every result failed. A replayed batch does not count again. |
| `repeats` | 8 | Matching request or operation fingerprints within their separate 128-observation windows before allowing another request. |

The optional positional timeout still supplies the default for **each** phase (1–7,200 seconds). Set `PI_BRIDGE_VERIFICATION_SECONDS` to override verification independently. The offline verifier's deadline includes checkout and seed initialization. Coding's attach deadline encompasses checkout, startup and pipe I/O, and gives at most five additional seconds for setup and shutdown/export beyond the configured active seconds. An attach timeout (including checkout/startup) is an execution failure unless the ledger captured an active-time stop. A shutdown-grace timeout is separate from both. Usage and budget counters are independent of RPC bytes, frame counts and progress deltas.

For example, set `PI_BRIDGE_CODING_BUDGET='{"activeSeconds":1800,"requests":120,"cost":20}'` and `PI_BRIDGE_VERIFICATION_SECONDS=900`. The bridge reports soft warnings at observed 80% thresholds, local-only limits and typed stop reasons with observed/limit values. The coding ledger distinguishes a reserved POST from a finished stream, and missing usage is `unknown` or `partial`. Token/cost limits react to final snapshots, so observed usage can overshoot by one response; unreported usage is not bounded by those counters. Pi session statistics are sampled briefly and separately at settlement; a missing reply does not block orderly shutdown or patch export. They are not added to the per-stream ledger. A successful dispatch must have at least one reservation and no outstanding reservations; missing token counts alone do not invalidate a metered run. Charge controls and malicious credential use require provider controls, a broker or enforced egress; the bridge is not a billing boundary.

The watchdog correlates normalized, task-keyed request and tool fingerprints with tool results and a bounded Git workspace-change sample relative to the reviewed checkout, including staged and committed edits. It retains no raw commands, tool output or fingerprint history on disk. A matching command on a changed sampled tree is not a repeated operation. This is heuristic: noisy output, untracked/ignored or oversized changes, or failed workspace sampling can limit detection. Unique low-value activity still hits the request or active-time budget. A lengthy build is not judged by output volume. Pi's agent-level retry and cache warming are disabled in this mode. The SSE code forbids redirects and uses a one-shot request body to prevent Undici replay on HTTP 421. The bridge doesn't retry within a segment. OAuth refresh traffic is not a model POST; the active deadline also covers it while coding.

A budget stop is not completion. It cannot reach verification or publication. At a settled stop, stdin closes normally; at the active deadline Pi gets a bounded shutdown opportunity. The container tries to export a patch (at most 1 MiB) before removal. `bridge status "$queue" "$task_id" --execution-checkpoint` shows it as `patchBase64` plus bounded `diagnostics` when available. This unverified patch is **private plaintext-equivalent SQLite data**; it may contain sensitive or unsafe changes. It is for local inspection, never automatically applied or published. A patch can be absent (nothing changed, oversized export, stuck process, hard kill or failed cleanup). A hard kill can leave the last flushed ledger or patch in the private task-named scratch directory; inspect it only after confirming container removal. A torn ledger is unknown, not zero. Cancellation still wins the task/owner fence and suppresses checkpoints and publication if it wins before the publication fence; there is a race with any model send already entering the transport before the container is stopped.

Only a Codex HTTP 429 with a consistent structured `usage_limit_reached` type/code in a bounded JSON error body is confirmed quota. It stops admissions for that segment, even without a reset timestamp. A known `rate_limit_exceeded` is transient throttling, and an unrecognized/malformed 429 or `insufficient_quota` is ambiguous. Explicit auth/entitlement, billing-configuration, other HTTP/network and local errors are separate. A local limit/cancellation takes precedence. Diagnostics keep only allowlisted status/code/time fields, never raw bodies or arbitrary provider messages.

## Opt-in quota suspension (#18)

Reserve **one empty, canonical `0700` checkpoint slot per task**, owned by the bridge/worker UID. Back it with an administrator-enforced hard block and inode limit on a trusted local filesystem (e.g. dedicated filesystem or project quota). Reserve capacity per slot **and across the installation**, including retained generations and filesystem overhead. Docker binds and free-space checks do not impose or verify filesystem quotas. Never place the slot on the queue, host-root, Docker data or credential filesystem without a separate hard allocation. Reject shared or nested mounts, ACL grants and mutable/symlinked ancestors. Keep the separately provisioned installation registry private, canonical and stable. All clients for an account quota must use the same registry, configured group name and registered queue. The registry refuses a second queue for that group, including a copied DB at a different path. Other groups can use their own queues. This is an administrator-declared binding, not account discovery: it does not coordinate outside Pi clients, mismatched group names/registries, other installations or supervised runs that omit quota configuration.

```sh
export PI_BRIDGE_QUOTA_SLOT=/absolute/private/empty-task-slot
export PI_BRIDGE_QUOTA_REGISTRY=/absolute/private/installation-quota-registry
export PI_BRIDGE_QUOTA_GROUP=codex-team-budget       # administrator label, never a credential
export PI_BRIDGE_DOCKER_MODEL=openai-codex/gpt-6.2-sol # explicitly selected built-in model
# Use the usual owner-approved `github run` with reviewed digest, base, image and test argv.
# If it returns WAITING_QUOTA, inspect the saved task and next eligible time without contacting the provider:
bridge status "$queue" "$task_id"
# After independently confirming quota (e.g. in the account's usage UI), explicitly authorize coding.
# Use the same base, image, test argv, budget settings and approved Codex account:
PI_BRIDGE_QUOTA_RESUME=owner-confirmed bridge github resume "$cfg" "$queue" "$task_id" "$base" "$image" '["./verify.sh","ok"]'
```

With opt-in set, `github run` reports `WAITING_QUOTA` normally (exit 0, no publication). Without `PI_BRIDGE_QUOTA_RESUME=owner-confirmed`, `github resume` only reads the queue, even after the cooldown. A cooldown expiring does not prove that the account has capacity. Set the confirmation for a single invocation after checking quota independently, or separately configure the [scheduled quota policy](#scheduled-quota-availability-23). This is authorization to continue coding and **can use model tokens**; do not use it to test quota. No fresh GitHub approval is needed for unchanged evidence. Continuation uses the same task ID, exact saved Pi session and fixed `/workspace`, verifies effective model and `low` thinking, and sends a short bridge-owned message instead of submitting the assignment again. A reloaded session does not itself run anything. A changed image, Codex account, budget, publication scope, relevant policy or approval blocks continuation. Auth is staged fresh in tmpfs; restore the same approved account if its login is invalid. No automatic task claiming is added.

Eligibility is no earlier than 15 minutes after confirmed exhaustion, delayed by a later valid `Retry-After`, `retry-after-ms` or Codex `resets_at` / `resets_in_seconds`. The shared SQLite group holder and cooldown fence competing attempts, including across restart. The first request of an explicitly authorized continuation must complete successfully before tools or compaction are admitted; this request is capped at 30 seconds and 1 MiB of provider response. If it receives confirmed quota exhaustion, coding suspends again. Manual resumption needs a fresh operator confirmation; scheduled resumption has a separate attempt ceiling. A partial response, inconclusive result, unknown charged usage, auth failure or local limit pauses for inspection. Request reservations, compaction attempts, active milliseconds and known token/cost totals carry forward; waiting time is separate. An observed rejected quota request still consumes a send reservation. For compatibility, status reports the continuation count and earliest eligible time as `probeCount` and `nextProbeAt`. Task-level repeat fingerprints are process-local, not an exactly-once guarantee for commands a model may independently decide to issue again.

A resumable generation is sealed only after settled RPC, clean close and confirmed container removal. The dedicated workspace/session are flushed, the exact JSONL and completed tool boundary validated, and a digest committed in the SQLite owner fence. Resume copies the sealed generation into a new writable generation, leaving the last validated copy private and unmounted. An unexpected exit during coding/probing or the filesystem/SQLite fence never authorizes a replay. After orphan removal, an interrupted generation without a publication intent becomes `PAUSED_RECOVERY`. Status reports the sealed and latest generations, elapsed waiting, last observed usage and whether latest accounting is uncertain. Newer files may survive privately, but writes since the last seal, partial tools, external effects, temp directories and live process state are not guaranteed. A seal lost before its SQLite commit stays inspection-only. An explicit `github resume` against an abandoned active task performs cleanup and recovery, not continuation. Never open a lost/torn session via newest-session discovery, and never retry a remote write after an uncertain push/PR/comment; use `github reconcile`.

Retain at most eight generations, bounded to 512 MiB of workspace data, a 32 MiB transcript (early guard at 24 MiB) and 64 MiB per workspace file. The store preserves ordinary files (including ignored/untracked work and the Git index), modes and symlink text, not special files, hard links, xattrs or arbitrary filesystem metadata. Cancellation retains sealed and in-progress generations for private inspection and fences new sends/publication; it cannot undo already admitted effects. No automatic expiry or upload. For inspection/disposal, stop any active dispatch and the queue worker, reconcile scoped containers, then review only inside a suitable isolation boundary or archive/delete the slot offline. Never execute commands in a retained tree on the host. Storage-limit and uncertain states are terminal for automatic execution. If discarding data, keep the queue/audit records and allocate a different slot for a new authorized task; never recycle the consumed assignment or repoint its pinned slot.

## Scheduled quota availability (#23)

Automatic continuation is default-off, independently of work intake. Both settings below default to `disabled` and require administrator-controlled YAML. Neither setting grants credential-risk acceptance or GitHub task approval.

```yaml
quota-availability: owner-enabled
# Optional and separate: authorizes a metered model request on eligible ticks.
quota-continuation-fallback: owner-approved
```

- **Automatically dispatched tasks:** rebuild the trusted worker image, review and pin it in the dispatch profile, and pre-provision `PI_BRIDGE_QUOTA_ROOT` as a canonical absolute `0700` directory owned by the bridge/worker UID. Use a dedicated local filesystem with hard block **and** inode limits for all retained slots and an active copy; the bridge does not impose disk quotas. The loop allocates a private slot per new task when the root and `quota-availability` are both configured. Only the original dispatch scope can continue its tasks; keep the same queue, registry/group, root, account, repository opt-in, base, image and execution/approval settings. With both flags enabled, the running loop checks its own due suspended tasks before claiming new work, including after a restart. No separate timer, task ID, `PI_BRIDGE_QUOTA_RESUME` or new human approval is needed. The persistent dispatch credential-risk gate still applies. Restart the loop after changing the policies; changing YAML affects the **new-work** activation cutoff but does not itself renew or erase consumed approval. The standalone `resume` and `quota-check` commands do not execute automatic-dispatch tasks.
- **Supervised tasks:** `github quota-check` evaluates one known suspended task ID and exits. Run it from a trusted local timer if desired. It does not scan for work, accept approvals or enable `github dispatch`. Use the same approval scope and execution settings as the original run; supplying a separate trusted quota-policy file avoids disturbing any automatic intake cutoffs. The timer cannot take the worker lock while another loop or command owns its queue.

**Provider finding:** the pinned Pi 1.7.0 `openai-codex` OAuth adapter uses the ChatGPT Codex Responses transport. No documented, account-bound non-generation signal that establishes availability for this model and subscription was identified. The [Codex usage dashboard](https://chatgpt.com/codex/settings/usage) is for manual inspection; [API organization usage](https://platform.openai.com/docs/api-reference/usage) is not a capacity signal for the staged ChatGPT OAuth account. The bridge does not call private dashboard endpoints or treat generic 429s, auth/billing failures, reset timestamps, or silence as availability. With only `quota-availability` enabled, a tick reports that no supported metadata check exists and does not start a quota-check container, refresh credentials or send a model request. Normal new-task dispatch, if separately authorized, still runs.

If the owner explicitly enables the fallback, the first model request **continues the real task** instead of making a throwaway generation. Use the same reviewed base, image, model, verification argv, limits, registered queue and staged Codex account as the original task. Keep credential-risk acceptance separate:

```sh
PI_BRIDGE_GITHUB_ACCEPT_RISK=owner-approved bridge github quota-check "$cfg" "$queue" "$task_id" "$base" "$image" '["./verify.sh","ok"]'
```

- An eligible tick reserves one continuation in SQLite before launch. The worker reserves one primary POST before sending, with no retries, at most 30 seconds from the budget guard starting, and a 1 MiB provider stream cap. Only a complete, metered response opens tools, compaction and further requests in that same run, under the original cumulative budgets. These are local guards, not guarantees about tokens already generated upstream. A missing, incomplete or ambiguous result pauses instead of guessing. Confirmed typed quota exhaustion with a valid new seal waits again.
- There are at most three unattended continuation claims per task (manual supervised claims also count toward this ceiling). At the ceiling the loop leaves its task suspended for inspection; only a supervised task can then be explicitly resumed. A failed or rejected check backs the account group off from settlement for at least 15 minutes, or until a later valid provider deadline. Missed ticks do not accumulate. An interrupted or uncertain attempt is never replayed after recovery. Each queue has one worker slot; use separate registered queues for unrelated accounts that need independent execution.
- The bridge rechecks consumed approvals, repository/observer, reviewed base, config and staged account before launch and before publishing. The updated image also binds the Codex transport account for every durable request, including after credential refresh. Removing either setting disables future scheduled sends; a policy change during a tick stops at the next gate, not necessarily before an in-flight request. Use `cancel` to stop active coding. The same verification and draft-PR fence apply; inspect an uncertain publication using read-only `github reconcile`, never another write attempt. Stop scheduling a terminal task and inspect `status` if it pauses or the command fails.

## Offline Maven verification

Build a trusted worker image with a **Maven local repository seed** at `/opt/pi-bridge/maven-seed`. The bridge runs the image with a read-only root filesystem in both stages. At startup each container copies that seed into its own writable `/maven-local` tmpfs, and the worker sets `MAVEN_OPTS=-Dmaven.repo.local=/maven-local`. Maven can write local metadata and artifacts without changing the seed or sharing anything writable with the other stage. The copy is disposable and capped at 512 MiB, counted against the container's existing memory limit. With no seed directory the local repository starts empty.

For example, from a **separately reviewed trusted checkout** with the same Maven version, goals and profiles you intend to verify, populate a clean directory and build a local derived image. Do not warm it using unreviewed task code, a task's cache, or a full host Maven home. Use only artifacts and Maven metadata safe to disclose to both containers. Do not copy Maven settings, credentials or other host files into the context, and do not publish the image.

```sh
seed=$(mktemp -d)
# Run the precise goals/profiles needed by your verifier to collect plugins and dependencies.
mvn -B -ntp -Dmaven.repo.local="$seed/repository" verify
# Confirm the same goals work offline before selecting the image.
mvn -o -B -ntp -Dmaven.repo.local="$seed/repository" verify
du -sh "$seed/repository" # Leave room for build writes in the 512 MiB private cache.
cat >"$seed/Dockerfile" <<'EOF'
FROM pi-bridge-worker:local
ARG WORKER_UID
ARG WORKER_GID
COPY --chown=${WORKER_UID}:${WORKER_GID} repository/ /opt/pi-bridge/maven-seed/
EOF
docker build --build-arg WORKER_UID="$(id -u)" --build-arg WORKER_GID="$(id -g)" \
  -t pi-bridge-worker:maven-seeded "$seed"
# Use image pi-bridge-worker:maven-seeded with verifier argv '["mvn","-o","-B","-ntp","verify"]'.
rm -rf -- "$seed"
```

Use the same repository IDs and active profiles during warming and verification; Maven may consider cached artifacts unavailable if their repository IDs differ. Rebuild the seed for newly required dependencies. Missing dependencies fail verification offline; the bridge does not fetch them for the verifier. Projects needing a larger seed, live services, or external test downloads are outside this verifier's limits.
