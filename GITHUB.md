# GitHub issue and PR comment intake

The GitHub mode polls and collects **comments**, not jobs that a normal worker can claim. It never schedules Pi. The public GitHub CLI can poll and preview; **external execution is disabled**, including the previous same-UID `github run` path. Its exact-digest, atomic handoff is still tested with synthetic Pi and reserved for an isolated adapter.

## Host authentication and access

- Run as the dedicated Linux user `pi-agent` with its existing saved GitHub.com login in `gh`. No new credentials, App, OAuth flow, or token file configuration are required. The bridge doesn't log in, change scopes, or read or extract the token. To confirm that the saved login (not an ambient token) is usable, run the check below as `pi-agent` and verify the expected numeric ID.
- The bridge calls `gh api` at `/usr/bin/gh` (tested protocol: gh 2.46 and its `--include` format). If installed elsewhere, the local operator may set `PI_BRIDGE_GH` to an absolute path to the trusted executable. Do not select it from repository data or writable directories. The child uses the account's default saved login/configuration, with only the trusted host session bus settings retained for a credential store, if present. Token environment variables, host and config overrides, SSH agents, proxy overrides and the repository working directory aren't inherited. The request destination is fixed to GitHub.com; the bridge validates pagination links and never gives gh an absolute URL from a response. gh itself handles HTTPS and its normal redirect policy.
- The existing login needs visibility of each allowlisted repository and its issues, pull request comments and reactions; it needs permission to add status reactions if desired. Configured teams additionally require team and active-membership visibility in **their own organizations**, even for other owners' repositories. The current login's grants, organization SSO and team visibility apply. Missing or uncertain required read data blocks observation/approval; status writes are best-effort. Don't grant more access merely to work around an inaccessible scope. The allowlist restricts the bridge, not what a stolen host login could do.
- The authenticated account is resolved via `/user`, excluded from both authorship and reaction approval, and pinned by ID to the queue. Do not switch logins during operation. Treat account, gh executable/configuration, keyring and local config as trusted host inputs. Do not mount the gh config, token/keyring paths, runtime/session-bus sockets or host home into workers, and do not point credential mount options to any such file.

```sh
env -i HOME="$HOME" PATH=/usr/bin:/bin GH_PROMPT_DISABLED=1 \
  /usr/bin/gh api --hostname github.com user --jq '{id,login}'
```

If the saved login is in a desktop credential store, retain its existing `DBUS_SESSION_BUS_ADDRESS` and `XDG_RUNTIME_DIR` in that check, as the bridge does. Use the same executable path as the bridge. Do not print the token or refresh credentials as part of this check.

## Configuration

Use a trusted local YAML file and a dedicated private local queue directory as described in the [queue requirements](README.md#local-queue). Example (all placeholders):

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

- Only open issues and open PRs are in scope. This includes conversation comments on either and inline PR review comments (`/pulls/.../comments`). **Issue/PR bodies, review summary bodies, commits, code, diffs, and other metadata are not task instructions.** Text is sent as inert JSON data with source IDs; text can still inject instructions into a model. The bridge never writes model output to GitHub.
- An apparently unedited comment by an authorized human author is implicitly approved. For all other comments, including edits that REST cannot attribute to the original author, a qualifying `+1` must be from a currently authorized human and strictly later than `updated_at`. A same-second reaction does not count. The first successful poll for a repository records GitHub's HTTP `Date` and collects nothing; only new revisions or fresh approvals strictly after that cutoff can qualify later. For example, an old comment may qualify if reviewed and reacted to after the baseline. This also applies after restarting; don't delete the DB to fix a problem.
- The poller re-scans (within bounds) rather than trusting a high-water cursor that would hide deleted approvals or new reactions on old comments. It persists the baseline, observed approved text and hash, evidence (actor, reaction and timestamp), dedup ledger, and each thread's deadline. A newly approved revision resets the deadline; extra reactions on that revision don't. One batch contains only eligible revisions, oldest revision first, with stable tie-breaking. Preview fetches current comments, reactions and authorization and removes no-longer-approved revisions. The reserved handoff revalidates again and refuses a stale or mismatched digest. An inaccessible or malformed response never authorizes a batch. Preview can discover new approvals and restart the debounce. Concurrent poll/preview may hold the GitHub lock for a bounded scan or return a busy error; retry later. The poller can collect new revisions while a supervised task runs.
- The reserved handoff requires a matching digest and a due deadline; consumption and the shared queue claim are atomic. Normal workers cannot claim GitHub tasks, and local `retry` cannot copy one to the local backlog. Consumed revisions never replay, including after cancellation or an uncertain launch. No production command invokes this path yet.
- The poller posts best-effort `eyes` on observed approval, `rocket` on supervised queue claim, and `hooray` or `confused` on settlement (the last three apply to tasks already handed off, not previews). These are historical hints; they can lag, remain after edits, or be absent. Status writes are idempotent and do not approve anything. The queue is authoritative. The bridge logs diagnostics without remote response bodies, credentials or prompt text; preview and local task results explicitly expose untrusted text, so keep them private.

## Limits and residual risks

- REST supplies timestamps with second-level resolution and no atomic snapshot of comment, editor, reaction, or membership. The bridge compares exact text after fetching approval during dispatch, but cannot prove what a human saw, whether an edit happened in the creation second, or that a reaction/membership didn't change immediately afterwards. Pagination can move under concurrent changes. Where observed data is contradictory, the bridge refuses dispatch and requires a fresh preview. Revocation after launch does not cancel an in-progress model call.
- This is a bounded small-repository poller, not a bulk importer. A listing is capped at 20 pages and 16 MiB and a scan at 500 human comment candidates. Catalog resolution and each repository or dispatch scan have a 30-second monotonic API deadline; status writes have a separate 10-second budget. Limit failures fail closed. Foreground polling backs off for errors (at least 30 seconds and respects GitHub's supplied rate-limit retry time); a shared gh authentication failure or inaccessible allowlist entry can pause other sections. Schedule a reasonable interval for the host login's rate limit. A combined prompt must fit the normal 16 KiB queue input budget; the bridge does not silently truncate or split it. Update approved instructions or divide scope across threads. Snapshots and audit are local plaintext; retention is bounded, not automatically pruned. If storage is full, stop and arrange owner-reviewed offline archival rather than bypassing deduplication.
- Local Pi subprocesses get a clean environment and temporary home, but a program under the same OS identity can still read host files that account owns. Do not copy approved GitHub prompts into the local queue to work around this gate. No production checkout, Git write, merge, release or deployment is part of GitHub intake.

## Proposed supervised Docker dispatch (not implemented)

1. Add one foreground operator command on a **separate Docker-bound GitHub queue**, with an explicitly configured trusted image and an exact preview digest. Do not turn the poller into a producer of executable jobs. Under the existing worker lock, verify the bound engine/socket and complete orphan cleanup and queue recovery; then revalidate repository identity, current authorization, snapshot and digest under the GitHub lock and atomically claim exactly one batch. Release the GitHub lock before launching the container. Reuse Docker create/attach, cancel, timeout, removal and restart reconciliation. Do not consume the ordinary backlog or fall back to local Pi. If cleanup is uncertain, fail closed; never auto-replay.
2. Use the immutable repository ID and an explicitly reviewed commit for the job scope. Have a trusted host-side step fetch only the allowlisted remote and stage a read-only source snapshot (or disposable copy) into the container. Do not expose host `gh` authentication, SSH keys/agent, Docker socket, host home, host repo, queue or keyring. Treat repository code, build scripts and issue text as hostile, even after approval. Keep checkout, publishing and any GitHub writes outside the model; export diffs/results as untrusted data for separate human review.
3. Before any real external run, review the Docker control plane (rootful socket access is root-equivalent; use a dedicated host or compatible isolated control plane), bounded egress, disk/cache quotas and tenant separation, and provider cost limits. The existing Docker worker binds an exportable, writable Pi auth file; **do not bind the host's normal pi.dev login into an untrusted coding task**. Use an owner-approved broker or narrowly scoped, disposable model authorization, and prevent auth/config write-back. Test credential and host reachability with synthetic fixtures and obtain owner approval before adding the operator command. There is no unattended mode.
