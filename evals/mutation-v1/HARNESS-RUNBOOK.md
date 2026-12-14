# Simple CLI 测试生成 Harness 迭代操作说明书

适用范围为 Simple CLI 的 ReAct 模式和 Java/JUnit 5 测试生成。商城评测与复核开关已可本地执行。跨业务验证和服务器接入单独安排。

## 1. 冻结首轮结果

| 项目 | 首轮结果 |
| --- | --- |
| Agent 提交 | `8152c0c878076f506a4d6722a49304a69cf9bd89` |
| 模型与模式 | GLM-5.3-Flash，ReAct，每题一次 |
| 评测规模 | 5 道题、20 个独立植入的缺陷 |
| 正确版本 | 5/5 题交付可通过的测试，共 38 个用例 |
| 缺陷检出 | 19/20，95%，20 个缺陷均完成评分 |
| 运行成本 | 34 次模型请求，319,571 输入 Token，35,549 输出 Token |
| Agent 耗时 | runner 计时合计 594.2 秒，评分与校验另计 |

原有 8 个测试在 20 个缺陷版本上均通过。参考测试逐一检出了对应缺陷。这组数据用来验证题库。首轮在同一个商城工程上进行，用于后续回归对照。

唯一漏检是 `m05d`。用已有用户 ID 提交非法邮箱时，失败操作会删掉旧用户。Agent 检查了用新 ID 注册失败、用旧 ID 成功更新两种情况，漏掉了「已有 ID × 写入失败」。离线复核只改了失败尝试的 ID，就让同一条 JUnit 测试在缺陷版本上失败。

- 本地首轮报告 `evals/out/mutation-v1/baseline-glm-20261213/report.md`
- 本地首轮版本指纹 `evals/out/mutation-v1/baseline-glm-20261213/manifest.json`
- 本地漏检复核记录 `evals/out/mutation-v1/diagnostic-m05d-20261213/diagnosis.json`
- [冻结题集](../tasks/shop-mutation.v1.json)及[缺陷定义](mutants.json)

上述评测产物保存在本机 `evals/out/`。在服务器运行时，用新的目录归档结果。

## 2. 先跑无模型校验

在仓库根目录执行。Windows 下执行下面的 PowerShell 命令。已有 Maven 依赖缓存时，从校验命令前的日期变量开始即可。预热时把商城工程复制到临时目录，避免构建产物随 fixture 被复制到题目工作区。只校验题库时无需 Agent JAR 或模型密钥。

~~~powershell
mvn.cmd -B -DskipTests package
$fixtureWarmup = Join-Path ([System.IO.Path]::GetTempPath()) "simplecli-shop-$([guid]::NewGuid())"
New-Item -ItemType Directory -Path $fixtureWarmup | Out-Null
Copy-Item -Path evals/fixtures/fixture-shop/pom.xml,evals/fixtures/fixture-shop/src -Destination $fixtureWarmup -Recurse
mvn.cmd -B -f (Join-Path $fixtureWarmup 'pom.xml') test
$stamp = Get-Date -Format yyyyMMdd-HHmmss
$env:PYTHONDONTWRITEBYTECODE = '1'
py -3 evals/mutation-v1/run.py --check-only --out "evals/out/mutation-v1/preflight-$stamp" --jobs 4
~~~

Linux 下将 `mvn.cmd` 换成 `mvn`，将 `py -3` 换成 `python3`，并使用 shell 的日期命令生成不重复的输出目录。可直接执行服务器章节中的 Linux 校验命令。

检查新目录中的 `calibration/calibration.json`。预期 `original_tests` 为 8，`public_detections` 为 0，`reference_detections` 有 20 个 ID。某个缺陷校验失败时，先看该 ID 目录的 `maven.log`、`cases.json` 和 JUnit XML。

如果只是复跑**当前版本**的真实模型评测，使用下面已经存在的入口。每题最多 20 次模型请求，整轮 5 题。这条命令会消耗模型额度。

~~~powershell
py -3 evals/mutation-v1/run.py --provider glm --out "evals/out/mutation-v1/current-glm-$stamp" --jobs 4
~~~

GLM 需要 `GLM_API_KEY`。沿用现有进程环境变量或仓库根目录 `.env` 里的配置即可。首轮曾遇到 OpenCode Go 周额度耗尽和 DeepSeek 余额不足，完整成绩来自 GLM。

## 3. 实现一项可开关的 Harness 改动

**假设**是让 Agent 在交付前检查「操作结果 × 前置状态」，能补上状态组合的漏测。第一版用短的测试复核提示，在同一条 ReAct 执行链内完成。

| 位置 | 具体改动 |
| --- | --- |
| [Agent.java](../../simple-coding-agent/src/main/java/com/simplecli/agent/Agent.java) | 在 `runTraced` 组装当前任务上下文时调用一个小的判断方法。只有开关开启、且当前输入明确要求编写或补充测试时，才附加一段复核提示。每个任务的系统提示中只保留一份。 |
| [AgentTaskContractContextTest.java](../../simple-coding-agent/src/test/java/com/simplecli/agent/AgentTaskContractContextTest.java) | 用已有的录制客户端检查实际发给模型的消息。覆盖开关关闭、测试任务开启、中英文的写测试指令、只运行已有测试、普通问答、下一轮不继承提示。 |
| [run.py](run.py) | 新增 `--test-review`，取值 `off` 或 `on`，默认 `off`。通过现有 `JAVA_TOOL_OPTIONS` 通道把 `-Dsimplecli.react.test-review=true/false` 传进 headless JVM，保留已有的关闭模型重试设置。把开关值写入 `manifest.json`。 |
| [GitHub Actions 配置](../../.github/workflows/shop-mutation-eval.yml) | 本地对照入口验证后，在手动触发参数中加 `test_review`，默认 `off`。把参数传给 `run.py`，报告可追溯到开关值。 |

可直接使用下面这段作为第一版复核提示。

> 交付测试前检查涉及写入或更新的失败路径。按被测功能的实际行为，考虑目标记录不存在与已存在时是否应分别测试。已有数据的场景先准备原记录，再触发失败，并检查关键记录和相关计数是否按预期保留。沿用用户指定的测试范围和验证命令。

实现时沿用 `Agent.java` 的 `Current Task Context` 动态部分。首次试验只动这段提示和开关。交付仍走现有的写文件与测试命令，不增加单独的评审模型请求。测试路径、任务 ID、缺陷描述、参考答案均留在评测侧。

变更后先用 Maven 跑本地回归，再执行步骤 2 的无模型校验。

~~~powershell
mvn.cmd -B test "-Dtest=AgentTaskContractContextTest,PromptAssemblerTest" "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn.cmd -B -DskipTests package
~~~

## 4. 在同一环境跑 A/B

先跑一对完整的 5 题对照。A 关闭复核，B 开启复核。两组用同一份构建产物、同一个 Runner、同一模型、同一题集和评分脚本。各题沿用 20 次请求和 240 秒的 headless 预算，Agent 任务和模型请求均关闭自动重试。两组使用各自的新目录和临时工作区。保留旧的 19/20 作为历史记录，同时用这一批重新实测的 A 作为对照。

两组各运行一次，合计最多 200 次模型请求。按首轮规模估算，两组约 68 次请求和 71 万 Token，实际用量以报告为准。下面是顺序执行的命令，适合比较耗时。

~~~powershell
$stamp = Get-Date -Format yyyyMMdd-HHmmss
py -3 evals/mutation-v1/run.py --provider glm --test-review off --out "evals/out/mutation-v1/ab-$stamp-A" --jobs 4
py -3 evals/mutation-v1/run.py --provider glm --test-review on  --out "evals/out/mutation-v1/ab-$stamp-B" --jobs 4
py -3 evals/mutation-v1/compare.py "evals/out/mutation-v1/ab-$stamp-A" "evals/out/mutation-v1/ab-$stamp-B" --out "evals/out/mutation-v1/ab-$stamp.md"
~~~

### 对照表和判断标准

| 指标 | 读取位置 | 比较方法 |
| --- | --- | --- |
| 正确版本通过题数 | `report.json → total.original_passing_tasks` | 检查 B 是否维持 5/5。查看每题生成用例的实际 JUnit 结果。 |
| 检出数与具体缺陷 | `report.json → tasks[].mutants` | 逐个 ID 比较。优先检查 `m05d`，同时找出 A 已检出、B 漏掉的缺陷。 |
| 有效性 | `report.json → total.unscored` 和 `tasks[].exitReason` | API 配额、网络和评分环境问题单列保留。任一组缺数据时，这对样本只报告已验证结果。 |
| 请求和 Token | `report.json → total` | 分别记录输入、输出、请求次数及 B 相对 A 的变化。 |
| 耗时 | `report.json → tasks[].elapsedSeconds` | 比较每题和总和。报告写明使用 runner 对 headless 子进程的计时。 |

建议先把「5/5 题可运行、目标漏检被抓住、A 已检出的缺陷在 B 中全部保留」作为第一轮观察目标。若 A 和 B 都检出 `m05d`，记录该场景已覆盖，单轮无法确认增益来自开关。若 B 只在商城题上变好，继续保持默认关闭，并做下一节的跨业务验证。

## 5. 用不同业务验证，再决定是否默认开启

先准备一组独立题并冻结评分口径，再查看本组 A/B 输出。建议先做两道小题，每题 2 个缺陷版本，降低模型开销。

| 留出题 | 用户能看到的需求 | 校验要点 |
| --- | --- | --- |
| 库存预留 | 给预留与失败恢复写回归测试 | 已有预留记录的更新遇到库存不足时，原记录和可用库存保持一致。 |
| 配置更新 | 给配置的校验与保存写回归测试 | 对已存在的键提交非法值时，仍能查到原值，其他键保持不变。 |

这两题单独存放，继续使用独立工作目录和 JUnit 先过正确版、再测缺陷版的计分方法。当前脚本写死了商城目录和 5×4 的数量检查。新增题集时，用独立配置传入 fixture、参考测试、数量和缺陷定义，保留 V1 的现有行为与报告。

跨业务结果同样按缺陷 ID 对照。若要重复验证模型随机波动，先约定固定轮数和组别顺序，并保存全部结果。最终是否启用看两套题上的检出变化、用例可运行率和额外 Token。延迟分解留到下一项改动，因为本轮目标是先验证覆盖是否提升。

## 6. 在服务器运行流水线

服务器现在通过专用 SSH 账号接收 CI 构建通过的评测包。环境配置、触发方式、校验指标和失败排查见 [CI/CD 说明书](CI-CD.md)。先运行 preflight，再按需要手动触发真实模型评测。

## 完成时要留下的材料

- [ ] 关闭与开启复核的两份版本指纹和评分报告。
- [ ] 一张逐缺陷的 A/B 表，包含检出、新增漏检、无效记录和成本。
- [ ] 跨业务验证的题目与报告，以及是否启用的决定。
- [ ] 一次服务器手动运行的记录和汇总工件。
