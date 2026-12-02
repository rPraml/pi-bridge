# pi-bridge 2.0 – agreed MVP

Status: implementation in progress. PR [#36](https://github.com/rPraml/pi-bridge/pull/36)
contains tested v2 components, not an installable v2 dispatcher. The current CLI
still starts v1 commands; do not start the old dispatcher.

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

## Implemented components (not yet wired to dispatch)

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

## Remaining integration and release gates

1. Add the v2 CLI, foreground coordinator and exclusive installation ownership.
   Reconcile uncertain processes on restart before using the reaper or resetting
   any worktree. Observed descendant shutdown is best effort, not containment.
2. Bind authorized comment revisions and adopted issue bodies to durable claims,
   including immutable effective model/review/budget policy and revalidation.
3. Connect intake and the runner, checkpoint exact session references before
   continuation, and implement clarification and quota wake-up transactions.
   Use verified provider evidence and persistent account backoff, not message text.
4. Connect PR identity, report idempotency, optional review orchestration and
   scheduled cleanup, including private session retention or deletion.
5. Replace the old CLI and remove the v1 dispatcher and its obsolete tests/docs
   only when v2's end-to-end synthetic and native runtime checks cover the switch.

Until these gates pass, do not install v2 or point it at the old SQLite file.

## Host trust model
Pi runs with the full permissions of `pi-agent`, including potentially root-
equivalent host control if that account can use rootful Docker. Only trusted
authorized developer requests may be dispatched. Constrain the GitHub identity
and CI workflows, protect the default branch and require human merges.
A system prompt is not a permission boundary.
