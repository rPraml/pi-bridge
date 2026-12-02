# Roadmap

Active development: [v2 native workflow and remaining release gates](docs/v2-mvp.md).
The v1 milestones below are historical on the v2 branch.

- 0.0.1: local Java RPC proof of concept, CLI, process supervision, synthetic tests.
- 0.0.2: durable SQLite queue, limits, cancellation, audit and restart reconciliation.
- 0.0.3: Host `gh` issue polling, verified approvals, comments and status, and tested Linux Native Image support; no external execution without an isolated adapter.
- 0.0.4: OS-isolated execution (issue #3: supervised local Docker worker and credential separation).
- 0.0.5: supervised GitHub coding to a tested draft PR (issue #11): exact-digest dispatch, pinned checkout, separate Docker verification, host-side publication and read-only reconciliation. No unattended execution. Owner review of repository, isolation and credential risks is mandatory before a live pilot.
- Dispatch hardening, in order: [#16 streaming RPC and bounded diagnostics](https://github.com/rPraml/pi-bridge/issues/16), [#17 execution budgets and runaway protection](https://github.com/rPraml/pi-bridge/issues/17), [#18 quota suspension and same-task resumption](https://github.com/rPraml/pi-bridge/issues/18), then [#15 automatic dispatch](https://github.com/rPraml/pi-bridge/issues/15). Do not replay the failed #15 task.
- 0.0.6: default-off foreground GitHub dispatch for new approved work in explicitly opted-in repositories, one attempt at a time, with reviewed base pins and separate revocable local risk acceptance. Manual quota continuation stays separate; no automatic recovery.
- [#23 automatic quota availability detection and same-task resumption](https://github.com/rPraml/pi-bridge/issues/23) is a separate, default-off follow-up for already-authorized suspended tasks. Prefer non-generation quota signals; integrate the independent opt-in with #15 without replaying prior claims.
- Authenticated MCP Streamable HTTP sharing the queue follows dispatch hardening.
- 0.0.7: ChatGPT integration via secured Cloudflare ingress.
- 0.1.0: controlled implementation/review loops.

No release dates promised. Keep scope small. The [Baseline pilot](docs/supervised-dispatch-pilot.md) was the first live supervised dispatch; each new target must clear its own security gates. Each milestone requires tests and owner review. No automatic release.
