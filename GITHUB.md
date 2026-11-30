# GitHub issue and PR comment intake

The GitHub mode polls and collects **comments**, not jobs that a normal worker can claim. It never schedules Pi. A separate foreground command runs **one exact reviewed batch** with the tools-disabled Pi launcher. Do not schedule that command, pipe preview digests into it, or use these instructions to enable real external issue execution before owner review of isolation. GitHub authorization does not make repository content safe.

## Owner setup (not performed by the bridge)

1. Register a dedicated GitHub App. Disable webhooks; no callback, events, or user OAuth flow are needed. Give the app only the following permissions:

   | Permission | Access | Purpose |
   | --- | --- | --- |
   | Repository Metadata | Read (automatic) | Verify repository identity |
   | Repository Issues | Read and write | Read open issues, conversation comments and approvals; write status reactions |
   | Repository Pull requests | Read and write | Read inline review comments and approvals; write status reactions |
   | Organization Members | Read, **only if teams are configured** | Resolve teams and verify active membership, including inherited team membership as reported by GitHub |

   Do not grant Contents, Actions, Workflows, Administration, or other write permissions. GitHub does not offer a permission restricted to creating only these reactions; the installation and host are trust boundaries. If different permission sets are required, use separate Apps, configs and queues.
2. Install the same App with **only selected repositories** in every repository owner account that needs it. Each configured team's organization also needs an installation of that App with Members read approved by that org, even when none of the polled repositories belong to it. Each lookup uses that organization's installation, not the repository's token. Cross-owner use requires the App to be installable on those accounts, and each owner must approve its own installation. The public/private installation policy and organization grants are owner-managed. Check whether a membership-only installation can use no selected repositories on the target organization; do not grant broad access to work around setup restrictions.
3. Generate an App private key and store it on the **trusted bridge host only**. Use an absolute, canonical path to a PEM file (RSA PKCS#1 or PKCS#8), owned by the bridge account, mode `0400` or `0600`, with no symlinks or extra hard links. Protect the configuration and the key's parent directories from replacement. The App ID is numeric, not the OAuth client ID. The bridge signs an App JWT and requests short-lived installation tokens with only the installation's provisioned grants. It does not expose a configurable API host or follow redirects. Neither the App key nor tokens are put into Pi prompts, arguments, inherited environment or Docker mounts. Do not put credential material in YAML, the issue, or the queue.

## Configuration

Use a trusted local YAML file and a dedicated private local queue directory as described in the [queue requirements](README.md#local-queue). Example (all placeholders):

```yaml
app-id: 123456
private-key: /absolute/private/path/app.pem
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

Section names are arbitrary. A section's users **or** active team members can approve in every repository in the section, regardless of organization; they cannot approve in other sections unless authorized there too. Use exclusions for all bridge/worker service identities that GitHub presents as regular users. Bots, deleted/non-user actors, and comments marked as posted via an App are never instructions. GitHub can present delegated or automated activity as `User`; the bridge cannot prove a person clicked a reaction. Use dedicated, non-allowlisted automation identities and protect the human accounts.

`poll-interval` defaults to 15 seconds and must be positive. `debounce` defaults to 60 seconds and can be zero. Both accept Spring Boot duration syntax (e.g. `500ms`, `15s`, `PT1M`, or bare milliseconds), capped at one hour. Unknown/duplicate keys and duplicate repositories are rejected, including case variants and aliases resolving to the same numeric ID; redirected slugs must be corrected. Names are resolved through the API and IDs are pinned in the queue. Name reuse resolving to a different repository, user or team is rejected, not silently rebound. Review deliberate identity changes offline; don't edit a live DB. Use fully qualified `org/team` slugs. Restart the poll process after editing the config; use the same reviewed config for preview and run.

## Poll, preview and manually run

```sh
bridge() { java --enable-native-access=ALL-UNNAMED -jar target/pi-bridge-0.0.2-SNAPSHOT.jar "$@"; }
config=/absolute/private/path/github.yaml
queue=/absolute/private/path/github-queue

# Take a baseline or perform one poll; no Pi process is started.
bridge github poll "$config" "$queue" --once
# Or run just the poller in the foreground until Ctrl-C.
bridge github poll "$config" "$queue"

# Review the entire JSON prompt and its digest, including all comments and source IDs.
bridge github preview "$config" "$queue" owner-a/example 42

# Synthetic trials only until the owner approves external scope and isolation.
# Paste the digest for the exact prompt you just reviewed; do not automate this step.
bridge github run "$config" "$queue" owner-a/example 42 REVIEWED_DIGEST /absolute/path/to/trusted-pi 30
```

- Only open issues and open PRs are in scope. This includes conversation comments on either and inline PR review comments (`/pulls/.../comments`). **Issue/PR bodies, review summary bodies, commits, code, diffs, and other metadata are not task instructions.** Text is sent as inert JSON data with source IDs; text can still inject instructions into a model. The bridge never writes model output to GitHub.
- An apparently unedited comment by an authorized human author is implicitly approved. For all other comments, including edits that REST cannot attribute to the original author, a qualifying `+1` must be from a currently authorized human and strictly later than `updated_at`. A same-second reaction does not count. The first successful poll for a repository records GitHub's HTTP `Date` and collects nothing; only new revisions or fresh approvals strictly after that cutoff can qualify later. For example, an old comment may qualify if reviewed and reacted to after the baseline. This also applies after restarting; don't delete the DB to fix a problem.
- The poller re-scans (within bounds) rather than trusting a high-water cursor that would hide deleted approvals or new reactions on old comments. It persists the baseline, observed approved text and hash, evidence (actor, reaction and timestamp), dedup ledger, and each thread's deadline. A newly approved revision resets the deadline; extra reactions on that revision don't. One batch contains only eligible revisions, oldest revision first, with stable tie-breaking. Preview and run fetch current comments, reactions and authorization, remove no-longer-approved revisions, and refuse a stale/mismatched digest. An inaccessible or malformed response never authorizes a batch. Preview can discover new approvals and restart the debounce. Concurrent poll/preview may hold the GitHub lock for a bounded scan or return a busy error; retry later. The poller can collect new revisions while a supervised task runs.
- A matching digest and due deadline let `run` claim exactly one batch. SQLite records consumption and the shared queue claim in one transaction. Normal workers cannot claim GitHub tasks, and `retry` cannot copy one to the local backlog. Use `list`, `status`, and `cancel` for the printed task UUID. A consumed revision won't replay, even after cancellation, interruption, or a crash between claim and launch. A subsequent, independently approved revision can form another batch. A failed/incomplete result does not give permission to retry; inspect uncertain effects first.
- The poller posts best-effort `eyes` on observed approval, `rocket` on supervised queue claim, and `hooray` or `confused` on settlement. These are historical hints; they can lag, remain after edits, or be absent. Status writes are idempotent and do not approve anything. The queue is authoritative. The bridge logs diagnostics without remote response bodies, credentials or prompt text; preview and local task results explicitly expose untrusted text, so keep them private.

## Limits and residual risks

- REST supplies timestamps with second-level resolution and no atomic snapshot of comment, editor, reaction, or membership. The bridge compares exact text after fetching approval during dispatch, but cannot prove what a human saw, whether an edit happened in the creation second, or that a reaction/membership didn't change immediately afterwards. Pagination can move under concurrent changes. Where observed data is contradictory, the bridge refuses dispatch and requires a fresh preview. Revocation after launch does not cancel an in-progress model call.
- This is a bounded small-repository poller, not a bulk importer. A listing is capped at 20 pages and 16 MiB and a scan at 500 human comment candidates. Catalog resolution and each repository or dispatch scan have a 30-second monotonic API deadline; status writes have a separate 10-second budget. Limit failures fail closed. Foreground polling backs off for errors (at least 30 seconds and respects GitHub's supplied rate-limit retry time); a shared App failure or one inaccessible allowlist entry can pause scans for other sections. Schedule a reasonable interval for your installation's rate limit. A combined prompt must fit the normal 16 KiB queue input budget; the bridge does not silently truncate or split it. Update approved instructions or divide scope across threads. Snapshots and audit are local plaintext; retention is bounded, not automatically pruned. If storage is full, stop and arrange owner-reviewed offline archival rather than bypassing deduplication.
- The one-shot launcher disables coding tools, extensions, project-context discovery and persistence and starts with an empty workspace, but **it is not OS isolation**; the launcher, optional profile and provider are trusted. A process running as the same OS identity may still be able to read host data. Use synthetic profiles for trials. Before any real external issue execution, review separate identities and credential isolation, scoped network egress, storage/cost budgets and recovery. The existing Docker worker shares exportable provider credentials and uses a rootful control plane; this feature never dispatches into it. No broad Git credential, checkout, automatic Git write, merge, release or deployment is part of this mode.
