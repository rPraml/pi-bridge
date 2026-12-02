# pi-bridge 2.0 – agreed MVP

Status: implementation in progress. PR [#36](https://github.com/rPraml/pi-bridge/pull/36)
contains tested v2 components and an explicit, local foreground coordinator,
not an installable v2 dispatcher. Do not start the old dispatcher.

## Operating model
- Dedicated host account `pi-agent`, normal local Pi installation and developer
  tools (`git`, `gh`, `ssh`, Maven, npm, Docker, Pi extensions and subagents).
- The GitHub issue is the conversation and control interface.
- Authorized 👍-approved assignment comments initiate tasks; subsequent answers
  by authorized developers to active clarification requests need no additional 👍.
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

- `IssueOptions` parses standalone directives outside fenced blocks. It does not
  authenticate input or enforce local model policy; its caller must pass a
  verified snapshot and resolve options against trusted configuration.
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

## Remaining integration and release gates

1. Bind authorized comment revisions and adopted issue bodies to durable claims,
   including immutable effective model/review/budget policy and revalidation.
2. Connect intake to the coordinator and implement clarification and quota
   wake-up transactions. Use verified provider evidence and persistent account
   backoff, not message text.
3. Connect publication, report idempotency, review orchestration and scheduled
   cleanup, including private session retention or deletion.
4. Replace the old CLI and remove the v1 dispatcher and its obsolete tests/docs
   only when v2's end-to-end synthetic and native runtime checks cover the switch.

Until these gates pass, do not install v2 or point it at the old SQLite file.

## Host trust model
Pi runs with the full permissions of `pi-agent`, including potentially root-
equivalent host control if that account can use rootful Docker. Only trusted
authorized developer requests may be dispatched. Constrain the GitHub identity
and CI workflows, protect the default branch and require human merges.
A system prompt is not a permission boundary.
