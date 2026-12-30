# Offline QA evidence / 离线回归证据

The archived Windows run `20261229-194108-092921` reported 148 passed, 0 flaky. This is a redacted per-case status snapshot of the recorded offline run, not a new execution. The source revision is recorded in `summary.json`.

The 148 cases include 18 mock LLM fault-injection cases and 76 native JUnit specialty cases bridged into pytest. Full coverage details are in [QA README](../README.md). Real-model results are separately frozen in [first-run](../first-run/README.md).

Independent source verification of the original 20 generated patches passed 18/20 functional tasks and 114/116 JUnit executions. The original end-to-end result remains 16/19 valid tasks. One valid failure exhausted its request budget; two failed on exception-contract expectations. One run was invalid due to network failure. Subsequent offline fixes clarified task exception contracts, Bash pipefail and budget closing hints. No second real-model batch is claimed.
