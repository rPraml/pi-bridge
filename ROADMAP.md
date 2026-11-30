# Roadmap
- 0.0.1: local Java RPC proof of concept, CLI, process supervision, synthetic tests.
- 0.0.2: durable SQLite queue, limits, cancellation, audit and restart reconciliation.
- 0.0.3: Host `gh` issue polling, verified approvals, comments and status, and tested Linux Native Image support; no external execution without an isolated adapter.
- 0.0.4: OS-isolated execution (issue #3: supervised local Docker worker and credential separation).
- 0.0.5: supervised GitHub coding to a tested draft PR (issue #11): exact-digest dispatch, pinned checkout, separate Docker verification, host-side publication and read-only reconciliation. No unattended execution. Owner review of repository, isolation and credential risks is mandatory before a live pilot.
- 0.0.6: authenticated MCP Streamable HTTP sharing the queue.
- 0.0.7: ChatGPT integration via secured Cloudflare ingress.
- 0.1.0: controlled implementation/review loops.

No release dates promised. Keep scope small; first real pilot is Sortghost after security gates. Each milestone requires tests and owner review. No automatic release.
