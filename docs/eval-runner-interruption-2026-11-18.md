# 评测中断后怎么保留结果（2026-11-18）

本轮改在 `eval-harness`，基于 `2cdc0a2`。目标是给通用 Java 评测运行器补上中途留档：第一题跑完后，即使整个批次被终止，仍能查到第一题的验收结论，不把第二题缺失的证据算成模型失败或零消耗。

动机来自安全评测 v4：8 次计划运行中，5 次已完成，T3-B 外层进程中断后只有启动标记，最后 2 次未启动。现有材料不足以确定 T3-B 的模型请求数。这次在 `EvalRunnerMain` 内改动；v4 使用的外层运行器在 `safety-model` 分支，本次没有迁移它或改写那批结果。

## 本轮怎么执行

1. **复现。** 只用固定返回的假模型，按顺序跑三题。第一题通过，第二题的 Java 子进程启动后保持等待，这时从 Windows 强制终止进程树。用同一包分别关闭、打开 `--progress` 做对照。
2. **改进。** 尝试前保存任务 ID、模式、运行序号和尝试序号；验收后保存这一格的 `RunResult`。进度单独写在 `<out>.progress.json`，通过同目录临时文件原子替换。开关打开时，最终汇总在所有运行和可选 CSV 写完后再原子发布。
3. **验证。** 复测中断、正常完成、无效尝试重试、禁止覆盖旧结果、CSV 发布失败。用现有离线题库核对开关前后退出码、判定、请求与 Token 计数。

| 对照 | 不开 `--progress` | 开 `--progress` |
| --- | --- | --- |
| 计划 3 题，第 2 题执行时强制中断 | 0 条可从 JSON 读回，只有日志可见第 1 题通过 | 第 1 题验收结果完整；第 2 题标为待确认；没有最终汇总 |
| 正常跑完现有 3 个状态自测 | `invalid`（重试 1 次）、`model_failed`、`timeout` | 逐项状态、尝试次数、stub 请求、Token 和工具计数全部一致 |

上面的“正常跑完”指运行器完整写出了汇总。该题库刻意生成三种失败状态，两个批次都按预期退出 `1`。原始对照见 `evals/out/progress-recovery-20261118/verification-uUnVsu/evidence.json`（本地忽略目录，包含逐批 JSON、CSV 和日志）。Maven 定向回归 **46 项全通过**，包含 3 项新进程级测试；本轮真实模型调用 **0 次**。

## 如何使用与读结果

在 PowerShell 下可以用现有的假模型题库验证：

```powershell
mvn -q -DskipTests package
$runDir = Join-Path 'evals/out' ('progress-smoke-' + [guid]::NewGuid().ToString('N'))
$revision = git rev-parse HEAD
java -cp target/simplecli-1.0-SNAPSHOT.jar com.simplecli.eval.runner.EvalRunnerMain `
  --tasks evals/selftest/tasks.json --out "$runDir/result.json" `
  --eval-rules-commit $revision --progress --max-retries 0
Get-Content -Raw "$runDir/result.json.progress.json" | ConvertFrom-Json
```

- `result.json` 存在：最终汇总已发布。即使包含失败项，也仍是完整批次。
- `completedRuns`：已保留的各格最终结果。这里的“完成”包含判错和评测无效，具体看每条 `valid`、`passed` 和 `outcome`。
- `pendingAttempt` 非空：该尝试已被登记，结果尚未确认。这条记录在真正启动子进程前写入，既不能证明模型已调用，也不能证明未调用。不要给它补 0 请求或失败分，也不要据此自动补跑。`invalidAttempts` 是已记下的无效尝试数，明细仍在 `invalid_runs.csv`。如果正好在两次重试之间中断，`pendingAttempt` 可以为空，这也不代表每格已完成。
- 有进度文件但没有最终汇总：用已完成条目分析问题，不把它作为完整批次统计。进度文件初次占用文件名时若被中断，可能是空文件；空文件和遗留 `.tmp` 都不作为结果。此方式验证的是进程终止后的留档，不保证磁盘掉电恢复，也不回收遗留子进程、不续跑。

下轮先把同样的中断对照接到真正产生 v4 记录的外层运行器。验收标准是分开保存「已完成」「启动后证据缺失」「未启动」及预算状态，再考虑开启新一轮真实模型对照。
