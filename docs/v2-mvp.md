# pi-bridge 2.0 – agreed MVP

Status: implementation in progress. PR [#36](https://github.com/rPraml/pi-bridge/pull/36)
contains a local coordinator and an opt-in foreground GitHub issue intake.
There is no service installation in this milestone. Do not start the old dispatcher.

## Operating model
- Dedicated host account `pi-agent`, normal local Pi installation and developer
  tools (`git`, `gh`, `ssh`, Maven, npm, Docker, Pi extensions and subagents).
- The GitHub issue is the conversation and control interface.
- Authorized 👍-approved assignment and follow-up comments drive tasks. A future
  clarification workflow may accept authorized answers without additional 👍.
- Issue descriptions are context, not independent task authorization.
- Approved comments are assembled in chronological order. Ignore bot-authored
  status comments as instructions.
- Standalone `model:`, `thinking:`, `review:`, `budget:` lines outside
  fenced code blocks configure tasks. Validate values and enforce admin policy.
- Pi performs implementation, runs tests, commits/pushes and creates draft PRs
  itself via `gh`. It returns an implementation report; bridge posts it to
  the issue/PR with idempotent publication.
- Review is optional per repository; a separate Pi session reviews the diff
  and report. CI performs independent tests. No verifier container.
- Persist exact Pi sessions and one worktree per issue; resume the same session
  after questions, provider quota recovery and approved budget extensions.
- One active coding task initially. Quota exhaustion resumes automatically
  with backoff; estimated USD threshold is advisory, never described as a hard cap.
- A GitHub-confirmed PR closure (merged **or** unmerged) triggers cleanup:
  stop agent/descendants, remove worktree including dirty local changes, delete
  local branch and task session. Never delete an open PR's worktree.
- GitHub remote wins on controlled reconciliation; never reset files while
  an agent can still be editing them.
- New SQLite schema from scratch; no migration of old task data.
- Old Docker/budget/checkpoint classes and docs may be removed; no live v1
  service needs compatibility.

## Implemented components

- `IssueOptions` parses standalone directives outside fenced blocks and rejects
  duplicates. The GitHub intake authenticates the snapshot and resolves options
  against trusted configuration before claiming it.
- `NativePiRunner` uses installed Pi **1.7.0** RPC over JSONL, validates the
  effective provider/model/thinking level before prompting, and disables Pi's
  RPC-level auto-retry. This is not a guard against provider-internal retries.
  It waits for `agent_settled`, obtains optional cumulative session estimates,
  closes stdin and waits for shutdown. Exit, timeout, protocol failures and
  generic assistant errors are **not** evidence of provider quota exhaustion.
- Native coding and tools-disabled review use separate private session slots.
  A fresh run uses `--session-dir` and `--session-id`; continuation uses the
  exact existing path with `--session`. The bridge validates the session ID,
  file scope and header checkout. It never silently starts a fresh session in
  place of a missing one. Worktrees are not a security or process boundary.
- `TaskStore` persists v2 task identity, state and session/PR references in
  SQLite. `PullRequestReaper` can poll completed PR-bearing tasks through a
  GitHub read function: it verifies current PR number, repository ID on both
  sides, head branch and closure before moving through `CLEANUP_PENDING` to
  `CLOSED`. Both merged and unmerged closures qualify. A retry rechecks GitHub
  even if a previous local removal already finished. The reaper never deletes
  remote branches or clears session history.
- `WorktreeManager` creates from the fetched default branch, not the local base
  branch. Explicit reconciliation discards changes and conflicts in a stopped,
  registered task worktree only after fetching the existing task branch. A
  missing remote task branch is not authority to delete unpublished work.

## Local coordinator and recovery

The experimental `coordinator run` command handles one explicitly selected local task in
the foreground. It does **not** read assignments from GitHub, publish, schedule
review, check quota or run the reaper. Use trusted configuration and input;
native Pi code has the permissions of the dedicated Linux account. Instructions
to work locally are not enforcement against tools making remote writes.

```text
coordinator run ROOT CLONE OWNER/REPO REPO-ID BASE-BRANCH PI AGENT-DIR PROVIDER MODEL THINKING ISSUE [--submit|--confirm-stopped]
```

- Use one canonical mode-0700 `ROOT` per installation on a local filesystem,
  and one dedicated trusted Git clone for that root. Do not share the clone with
  another installation or replace the lock file. Configure a GitHub origin and
  the numeric repository ID. The same paths, repository, branch and Pi profile
  must be supplied on restart. The v2 database and transcripts are private
  plaintext; never put secrets in assignments. No v1 queue migration is used.
- `--submit` reads a trusted assignment from stdin. Repeating the exact
  submission for the same issue reuses the task; a different payload is
  refused. Omit the option after restart to drive the already recorded task.
  The Linux file lock is held from before opening SQLite until after process
  cleanup and database close. SIGTERM interrupts the foreground caller; a clean
  observed Pi shutdown records `INTERRUPTED`. If shutdown cannot be verified,
  the durable in-flight state is retained.
- `PENDING → PREPARING → STARTING → RUNNING → DONE/FAILED`: persist the
  fetched base and boot ID before creating a worktree. Record the boot ID for
  each launch and the exact session path and Pi PID **before** sending a prompt. A branch
  left by an interrupted preparation is reused only at the recorded base.
  A partial or conflicting checkout, or one no longer based on the recorded
  commit, is never silently reset. SQLite changes
  are atomic; no transaction spans Git, GitHub or Pi I/O.
- GitHub reconciliation is read-only. Verify the configured repository identity
  and PR head/base, including closed PRs. Adopt one verified existing PR
  without launching Pi. A remote task branch without verified PR evidence,
  ambiguity, or a failed GitHub probe blocks execution. A fresh task otherwise
  starts from origin; interrupted local work is preserved. Neither coordinator
  nor reaper writes or force-pushes remote refs.
- After a reboot, the prior boot ID cannot name a live Pi process. On the same
  boot after an unclean exit the installation refuses other executions until
  the interrupted task is reconciled. A recorded live PID is non-overridable;
  if it is gone, use `--confirm-stopped` **only** after verifying Git, Pi and
  all task descendants are stopped. A PID may have been reused; err on the side of
  refusing. Graceful process-tree observation does not contain detached tools.
- An interrupted pre-prompt launch may reopen an empty slot. After the prompt
  fence the original assignment is never resent: at most one recovery turn
  uses the exact session and existing worktree. Missing history, a torn or
  terminal transcript, or an already attempted continuation requires local
  reconciliation (`RECOVERY_REQUIRED`), not a new Pi execution. A remote
  effect and a SQLite commit cannot be made atomic; the coordinator never
  guesses that an unconfirmed action is safe to repeat.

## GitHub issue control

`issues poll /absolute/config.json [--once]` is an explicit, foreground opt-in.
A poll visits the configured repositories serially (default interval: 30s).
Use a separate private coordinator root and dedicated clone per repository.
The configuration file must be canonical, regular and mode `0600`; keep it in
an administrator-controlled directory. `acceptNativeIssueExecution` is an
explicit acceptance of full native account access, not an isolation boundary.
The poller uses the saved host `gh` login. Its only GitHub write is creating the
approval comment (the login needs permission to comment on the issue). It does
not ask Pi to publish. Do not use a production task to test it.

Example configuration (substitute IDs, local paths and an installed allowlisted
model; `standard` is a local alias):

```json
{
  "acceptNativeIssueExecution": true,
  "pollSeconds": 30,
  "repositories": [{
    "root": "/srv/pi-bridge/example",
    "clone": "/srv/clones/example",
    "repository": "owner/example",
    "repositoryId": 123,
    "baseBranch": "main",
    "pi": "/usr/local/bin/pi",
    "agentDir": "/srv/pi-agent/config",
    "users": [456, 789],
    "models": {
      "standard": {"provider": "your-provider", "id": "installed-model-id", "thinking": ["low", "high"]}
    },
    "defaults": {"model": "standard", "thinking": "low", "review": false, "budget": 5}
  }]
}
```

1. After the first poll establishes the repository's activation time, put the
   assignment in an open **issue**. At the start of separate lines, optionally
   specify `model: standard`, `thinking: high`, `review: no`, or `budget: 2.5`.
   Omitted values use the local defaults. Model values are configured aliases;
   a thinking level must be allowed for that alias. Budget is in USD and the
   configured default is also the ceiling. Review and budget are stored
   intent, not an implemented review workflow or hard spending cap.
2. For a new issue opened by an authorized user, the bridge posts an approval
   comment automatically. Add 👍 to that comment to approve the current issue
   revision. For older issues or issues opened by someone outside the allowlist,
   an authorized 👍 on the issue requests the approval comment; it does not
   launch work. Nobody calculates or enters a hash. After editing the title or
   body, wait for the new approval comment and react to that one instead.

3. To add work to that task once it has an existing session, start a new
   comment with `pi-bridge: continue`, put the new instructions on the
   following lines, and obtain a fresh 👍. Eligible turns are ordered by
   creation time and then comment ID. Send approvals in that order; an older
   comment approved after a newer turn has been claimed will not be replayed.
   The same session and worktree are reused after the preceding turn settles
   successfully and the transcript is intact, provided no remote task branch or associated PR stops the
   coordinator. Follow-ups inherit the task's effective options and cannot
   change them. Edits to consumed comments never create a new turn.

The author of a follow-up and all approvers must be GitHub `User` records with
allowlisted numeric IDs. Observer and bot reactions are excluded, as are PR
threads and old instructions. The bridge only trusts an approval comment whose
recorded ID, author, issue and exact text it can verify. The reaction must be
strictly later than the comment's revision timestamp; if GitHub reports the
same second, remove and re-add the reaction.

The [REST Reactions API](https://docs.github.com/en/rest/reactions/reactions#list-reactions-for-an-issue)
provides the reactor's ID and a timestamp, not the content revision that they
saw. The issue's general `updated_at` is not a body revision ID. Even
[GraphQL's edit metadata](https://docs.github.com/en/graphql/reference/issues)
does not attach a content version to a reaction. The bridge therefore gives
each observed title/body snapshot its own approval comment and keeps its digest
in SQLite. An already observed edit invalidates the old approval, even if the
old bytes are restored later. REST polling cannot distinguish an edit and exact
restoration that both occur between reads.

The bridge re-reads the issue, comment and reactions before staging, before
launch and immediately before fencing the prompt. REST reads and an RPC send
are not atomic. A freshly approved revision can replace a staged event only
before the prompt fence and after the task is confirmed stopped. Once fenced,
changed evidence stops recovery rather than replaying the assignment. Invalid
options are reported in foreground stderr.

An approval-comment POST is fenced in SQLite. If its response is lost, the
bridge looks for its unique marker and verified author and does not repeat the
write. If the comment cannot be found, inspect locally; a new issue revision
can get a new request. An in-flight assignment recorded by the old approval
protocol is not silently replayed.

After an unclean same-boot exit use
`issues recover CONFIG OWNER/REPO ISSUE --confirm-stopped` only after verifying
that the old Git/Pi process tree stopped. The same authorization and prompt
fences apply. The local `coordinator run` command cannot drive GitHub-owned
tasks. No task or turn is resubmitted just because the process restarted.

## Native quota continuation (opt-in)

Pi 1.7.0 [RPC events](https://github.com/earendil-works/pi/blob/main/packages/coding-agent/docs/json.md)
expose the assistant stop reason and settlement, but not a structured provider
status, error code or reset deadline. Pi's retry events contain retry-loop
timings and error strings, not authoritative quota evidence. The coordinator
does not parse assistant text, error strings or tool output as provider signals.

An explicitly prepared **unbundled Pi 1.7.0** copy can use the existing reviewed
Codex SSE hooks with `worker/native-quota-runtime.mjs`. Prepare a separate
trusted copy of the Pi packages; never patch the installed service or its
credentials. Run `node worker/install-budget-hook.mjs <copy>/node_modules/@earendil-works <empty-link-dir>`
against that copy. Configure the repository's `pi` as a trusted executable
launcher that `exec`s Node with the copy's `pi-coding-agent/dist/cli.js` and
passes its arguments unchanged (do not launch the bundled entrypoint). Keep the
preload and its adjacent `execution-budget.mjs` together in trusted storage.
The preload checks the prepared sources and the coordinator requires a fresh
attempt ledger before sending any prompt. A stock or mismatched Pi does not
have this opt-in capability.

Add the following optional object to a repository in the issue configuration:

```json
"quota": {
  "runtime": "/opt/pi-bridge/worker/native-quota-runtime.mjs",
  "accountSha256": "<64 lowercase hex characters>",
  "initialSeconds": 900,
  "maxSeconds": 14400,
  "maxRetries": 3
}
```

The account fingerprint is the SHA-256 of the known Codex account identifier,
not a token or credential file. The adapter checks the account header before
every admitted POST. The poller coordinates all of its configured repositories
with the same fingerprint; unrelated accounts and other providers do not share
that cooldown. Run a given account under one configured poller, not independent
coordinators with non-overlapping installation roots. Omitting `quota` leaves
automatic quota continuation disabled. Only `openai-codex` over the reviewed
ChatGPT SSE endpoint is supported; other providers use the normal path.

- Confirmed `usage_limit_reached`, explicit `rate_limit_exceeded`, and reviewed
  HTTP 500/502/503/504/529 or typed SSE `server_error` failures can schedule a
  continuation. Bare/ambiguous 429, authentication, entitlement, billing,
  invalid configuration, unsupported endpoints, and untyped network errors do
  not. No fallback model or provider is selected.
- After an RPC-settled assistant error and clean shutdown, SQLite atomically
  stores the wait reason, next eligible time, account/policy binding, attempt
  count and trusted ledger. The transcript is flushed and fingerprinted before
  that commit; an older, missing, changed or torn transcript is not resumed.
  The account cooldown survives completion of the task that set it. The
  eligible time is the later of a valid `Retry-After`/`retry-after-ms` or
  structured quota reset and a bounded exponential backoff with jitter.
  Nothing is sent to check availability. A due continuation is a real,
  potentially metered attempt, not a throwaway probe.
- The continuation revalidates the original GitHub event and Git worktree,
  reopens the same session and sends only the bridge-owned recovery message.
  The attempt is reserved with the prompt fence; provider retries and
  WebSocket fallback are disabled. The first resumed provider request is
  bounded to 30 seconds from adapter startup and 1 MiB of stream data; tools
  and compaction remain blocked until a complete, metered response. The
  configured cap (1–8 continuations) is enforced across restarts. An uncertain
  interruption after leaving the waiting fence requires reconciliation, not
  another automatic attempt.
- The existing RPC `get_session_stats` samples cumulative tokens and estimated
  cost when available. It cannot certify billing, exact request counts or
  charges on failed requests. The reviewed transport ledger retains admitted
  requests, observed final usage, cached tokens and estimated cost across
  resumed segments. A missing usage sample is unknown, not zero spend.
  `budget:` is still stored intent; it is not an enforced task spending limit.
  Native tools and the adapter share an OS account; the private ledger is an
  integration boundary against accidental or external text injection, not a
  sandbox or a guarantee against malicious local tools.

## Remaining integration and release gates

1. Implement clarification wake-up transactions.
2. Connect publication, report idempotency, review orchestration and scheduled
   cleanup, including private session retention or deletion.
3. Replace the old CLI and remove the old dispatcher and its obsolete tests/docs
   only when end-to-end synthetic and native runtime checks cover the switch.

Until these gates pass, do not install v2 or point it at the old SQLite file.

## Host trust model
Pi runs with the full permissions of `pi-agent`, including potentially root-
equivalent host control if that account can use rootful Docker. Only trusted
authorized developer requests may be dispatched. Constrain the GitHub identity
and CI workflows, protect the default branch and require human merges.
A system prompt is not a permission boundary.
