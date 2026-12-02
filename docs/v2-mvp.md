# pi-bridge 2.0 – agreed MVP

Status: implementation in progress. This document describes the target, **not**
capabilities of the deployed v1 dispatcher. Do not start the old dispatcher.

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

## Scope of this foundation commit
- Standalone, typed issue options parser (authorization remains caller's duty).
- Git worktree creation and explicit closed-PR cleanup utility.

## Next implementation slices
1. Native Pi RPC runner, durable sessions and process-tree shutdown.
2. Fresh SQLite task store and GitHub approved-comment conversation state.
3. Issue poller/coordinator and report/PR idempotency.
4. Quota recovery, budget prompts and optional reviewer.
5. Poll PR state; safe automatic cleanup and restart recovery.
6. Replace old CLI and delete obsolete classes, docs and tests.

## Host trust model
Pi runs with the full permissions of `pi-agent`, including potentially root-
equivalent host control if that account can use rootful Docker. Only trusted
authorized developer requests may be dispatched. Constrain the GitHub identity
and CI workflows, protect the default branch and require human merges.
A system prompt is not a permission boundary.
