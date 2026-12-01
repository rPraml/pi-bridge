# Baseline pilot: supervised dispatch reference

On 2026-11-30, pi-bridge completed its first live supervised dispatch for [Baseline #34](https://github.com/rPraml/baseline/issues/34). This was a **single foreground run**, not unattended execution.

- **Inputs:** native pi-bridge [#12](https://github.com/rPraml/pi-bridge/pull/12) head `393fcb9568ff0405f1ecc113f318633e296d07e2` and Baseline `main` at `0ca92a9dbc953d90f26bd605b05c1cf380de15d7`. A separate [owner comment](https://github.com/rPraml/baseline/issues/34#issuecomment-7293885445) authorized changes only to the generic-positive fixture's `ServiceTest.java`.
- **Verification:** a fresh network-disabled, credential-free Docker container used an image-seeded Maven repository and ran `mvn -o -B -ntp -pl fixtures/generic-positive -am clean verify`.
- **Result:** task `3390b36d-11cb-43ce-a6ef-179f93d257d0` opened [draft PR #35](https://github.com/rPraml/baseline/pull/35) with only the requested file changed, and [notified the source issue](https://github.com/rPraml/baseline/issues/34#issuecomment-7294045440). The owner merged separately. The bridge did not merge, release, or deploy.

The [pilot-specific owner decision](https://github.com/rPraml/pi-bridge/pull/12#issuecomment-7293946716) accepted a staged credential copy and residual Docker bridge access. Read-only mounting prevented writeback, not disclosure, charges, or token rotation. GitHub reported Baseline `main` as protected, but the observer could not independently verify detailed rules or release-environment restrictions. Do not treat this pilot as clearance for another run.

## Repeat the procedure

1. **Check prerequisites.** Verify effective main protection, no publisher bypass, required CI, and no privileged integrations on task branches or draft PRs. Verify that an explicit owner decision covers the isolated execution, egress and credential scope.
2. **Prepare the artifacts.** Build and smoke-test merged pi-bridge `main`. Pin the target SHA and local image ID. Warm a fresh Maven seed from reviewed source and confirm that the selected verifier works offline without credentials.
3. **Baseline and authorize.** Run `github poll … --once` on a new private queue before the owner posts a separate scoped comment. The publishing account cannot authorize the task. After debounce, review all source IDs and exact text in `github preview`.
4. **Run once and verify.** Recheck the base, image, model and verifier, then use the [foreground dispatch procedure](../GITHUB.md#supervised-docker-dispatch-005) with the exact digest and separate staged auth file. Review the draft, queue status and cleanup. Use read-only `github reconcile` after ambiguous publication; never replay a claim. Any merge, release or deployment is a separate human decision.
