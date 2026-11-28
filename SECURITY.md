# Security requirements
Threats: malicious issue text/comments, repository instructions, compromised dependencies, prompt injection, arbitrary code execution, credential theft, path traversal, duplicate jobs, unauthorized MCP requests and resource exhaustion.

- Deny by default. Authenticate and authorize outside the model. Verify GitHub actor permissions and explicit approval; labels or issue text alone never authorize execution. Bind approval to exact scope/revision; changed scope requires reapproval.
- Repository allowlist, canonical paths, fixed executable and argument array; no shell interpolation. Reject symlink escapes. Never trust model output as policy.
- Separate trusted orchestrator from untrusted agent. Use dedicated OS identity/container/VM, restricted filesystem, network and resources; no host Docker socket, SSH keys, production data or inherited environment secrets. Worktrees are not a sandbox. Fail closed if required isolation is unavailable.
- Keep GitHub App private key and tokens in trusted service; short-lived scoped tokens. Minimize agent LLM credentials and prevent access to unrelated secrets. Redact logs, bound output and retention.
- Enforce concurrency, time, disk, output and cost budgets where supported. Terminate process trees using OS isolation in production. Audit authorization, task transitions and external effects without storing secrets.
- MCP: TLS, OAuth compatible with client, audience/scope checks, rate limits, origin validation where applicable, no unauthenticated public endpoint. Cloudflare is not a substitute for application authorization.
- Human approval for push/PR policy, merge and release; no automatic deployment. Protect main. Test adversarial inputs and restart behavior.
- 0.0.1 is local experimental RPC only, not safe for untrusted issues or public exposure. No production credentials in tests. Report vulnerabilities privately to repository owner; public reporting channel before publication.
