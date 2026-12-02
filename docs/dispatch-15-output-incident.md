# Incident: #15 dispatch hit an RPC output limit

Task `44f15050-d2de-43b6-89f8-cdf17e156335` ran for **9m 32s** on dispatcher/base `06722db` with Pi 1.7.0 and Sol High. The queue recorded `GITHUB_CODE_OUTPUT_LIMIT` before verification or publication.

## What failed

The old reader used the same error for **8 MiB cumulative stdout**, **256 KiB per JSONL record**, and **1 MiB cumulative stderr**. The first limit crossed was not recorded. Synthetic probes reproduced all three paths. Valid progress events counted toward stdout even when discarded, and one advisory `agent_end` could exceed the record cap by repeating complete messages. This was an RPC transport limit, not a confirmed provider quota failure. The run retained no provider error, token usage, or cost data.

The verifier never ran and GitHub had no branch or draft PR. The staged credential and containers were removed. Both comment revisions were consumed. The disposable workspace and in-memory Pi session are not recoverable; do not replay this task.

## What changed

[PR #19](https://github.com/rPraml/pi-bridge/pull/19) fixed [#16](https://github.com/rPraml/pi-bridge/issues/16): lifetime byte caps are gone, and records are validated incrementally. Assistant messages retain only the stop reason and bounded final text. Coding diagnostics retain numeric counters and available Pi session usage, not raw logs. See the [current limits](../ARCHITECTURE.md#protocol-and-limits).

Pi 1.7.0 can reopen a saved session, but an offline probe confirmed it has no RPC `continue` command. Session statistics report usage, not quota availability. The remaining work is [#17 execution budgets](https://github.com/rPraml/pi-bridge/issues/17), then [#18 quota suspension and resumption](https://github.com/rPraml/pi-bridge/issues/18), before continuing [#15](https://github.com/rPraml/pi-bridge/issues/15). Investigation and regression tests used no live model calls.
