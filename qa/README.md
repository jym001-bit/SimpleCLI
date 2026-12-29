# SimpleCLI 自动化测试

用一个任务理解整套框架。库存系统查不到商品时，原始 Java 代码会抛出空指针异常。测试先把这个小项目复制进临时工作区，让 SimpleCLI 通过真实文件工具读写源码，再把允许的变更移到独立目录执行 InventoryTest。只回复“已修复”、顺手改 README、把所有库存都改成 0 三种情况都应当被拒绝。

## 一条命令跑起来

在 SimpleCLI 仓库根目录准备 Git、Maven、JDK 17、Python 3.11 及以上版本。Windows 使用 py，Linux 使用 python3。第一次需要联网安装依赖和构建，默认用例中的模型响应全部来自本机。

    py qa/start.py

脚本在 target/qa-env 创建 Python 环境，安装测试依赖，构建 simple-eval 及其依赖，预热 Java 题目项目的 Maven 缓存，再调用 qa/run.py。指定已有 JAR 时用 SIMPLECLI_EVAL_JAR 配合 run.py，start.py 始终构建本地版本。

### 常用命令

以下按 Windows 写，Linux 将 target/qa-env/Scripts/python.exe 换成 target/qa-env/bin/python。

    target/qa-env/Scripts/python.exe qa/run.py --suite core
    target/qa-env/Scripts/python.exe qa/run.py --suite coding
    target/qa-env/Scripts/python.exe qa/run.py --suite judge
    target/qa-env/Scripts/python.exe qa/run.py --suite pipeline
    target/qa-env/Scripts/python.exe qa/run.py --repeat 3
    target/qa-env/Scripts/python.exe -m pytest qa/test_coding.py -k "t08 or false_fix" -v

使用 --baseline 指定前一次同套件 summary.json 路径。未指定基线时，重复执行以首轮为对照。任意一轮断言失败、异常、跳过或无用例都会返回非零。测试收集和启动异常会中止后续轮次。

## 用例清单

| 分组 | 数量 | 验收内容 |
|---|---:|---|
| core | 22 | Java 非交互入口、文件读写、顺序、错误恢复、预算、超时、文件边界、服务繁忙重试、输出中断 |
| coding | 23 | 20 个参考补丁回放，以及空改动、越界改动、错误实现三个反例 |
| judge | 4 | 调用顺序颠倒、同轮假恢复、缺失反馈、目标文件错误 |
| pipeline | 5 | Java 批量执行器正反对照、无效样本统计、基线变化、写入审批拒绝 |

| react | 33 | 6 项 ReAct 消息协议、17 项预算、2 项终止、8 项执行内核 |
| context | 26 | 历史压缩与双摘要，保留工具调用配对、失败回滚、上下文不增长 |
| tree | 17 | 会话分支、历史重建、损坏日志、恢复、上下文与工作区联动 |
| fault | 18 | LLM 依赖故障注入：畸形 JSON、SSE 中断、响应超时、工具调用循环、HTTP 500/429、空 SSE 流 |

单次完整执行共 148 项（72 项 Python 用例，其中包含 20 个参考补丁回放和 18 项 LLM 故障注入，76 项独立 JUnit 专项通过 Python 桥接）。测试统计以 Pytest 用例为单位，内部 Maven 的 JUnit 断言单列。反例通过表示框架发现了错误。

## 代码入口和证据

- qa/conftest.py 建立临时工作区、独立用户目录和本机随机端口。模型服务用 SSE 流式返回工具调用。Java 实际执行工具，后续请求携带工具反馈。
- qa/files.yaml 管理文件边界数据。qa/judge.py 检查失败与成功的工具调用 ID、轮次及反馈。工具顺序仅在题目明确要求时用于验收。
- qa/coding.py 复用 evals/tasks/tasks.json 中 t04～t23 的 20 道题（包含原 6 道和新增 14 道）。测试在工作区外应用参考补丁，模拟模型按步骤返回读取和写入指令。独立验收核对允许修改的文件、源码变化及测试变更。t05～t07 与 t10～t23 加载隐藏 JUnit 测试，其余使用任务指定的现有回归测试。检查 Maven 返回码、测试报告存在性、指定测试实际执行且无失败或跳过。
- qa/test_pipeline.py 通过真实 EvalRunnerMain 执行同一库存题的正确修改和空提交，验证 Java 批量执行器与统计入口。qa/model_batch.py 的真实模型执行沿用 Java 原有题目验收规则。Python 的独立回放检查只用于 coding 组。
- qa/test_faultinjection.py 只使用 qa/conftest.py 的本机 Mock SSE 服务器注入 LLM 依赖故障，不调用真实模型。
- .github/workflows/agent-qa.yml 对 Ubuntu 与 Windows 分别执行一键入口，失败也收集报告，并上传各模块 JaCoCo 覆盖率报告。

## 如何读报告

每轮在 target/qa/时间戳 目录单独保存。先用浏览器打开 report.html，点击对应测试的 Execution 查看调用和退出信息。若浏览器限制打开本地文本附件，可按用例名检索 cases.jsonl。

| 文件 | 用途 |
|---|---|
| report.html | 可独立打开的 Pytest 测试报告，含 Flaky 列表区块 |
| cases.jsonl | 每项执行后追加状态、阶段、错误摘要及已取得的证据，中断后可回查；重跑通过的失败用例 status 为 flaky |
| summary.json | 汇总、逐项状态、JAR 指纹、flaky 计数及对比变化。changes 的两项依次表示旧状态和新状态，null 表示该轮没有这道题 |
| junit.xml | CI 可读取的测试结果 |
| reruns/ | Flaky 重跑各次的 junit.xml 与 cases.jsonl |
| allure-results/ | Allure 原始数据。安装 Allure CLI 后执行 allure serve 加本目录路径 |

看到红色先找失败层次。进程启动异常先查 JDK 与 JAR。Maven 没有 XML 报告先查依赖和编译。业务断言失败再查文件差异和 JUnit。模型请求预算为 2 时，前两次允许执行，第三次被拒应返回退出码 2 和 budget_exhausted。恰好第二次正常结束返回 0，第二次发生普通错误仍应归为 error。

## Flaky 检测

qa/run.py 在本轮首次执行结束后，对状态为 failure/error 的用例自动重跑，最多 2 次（使用 `--lf` 仅重跑失败用例）。首次重跑或第二次重跑通过时，该用例最终标记为 `flaky`；两次重跑仍失败则保持失败。`summary.json` 增加顶层 `flaky` 计数和 `counts.flaky`，`cases.jsonl` 中对应记录 `status` 改为 `flaky`（保留 `first_status` 与原诊断，并记录 `reruns` 次数），`report.html` 末尾追加“Flaky 列表（失败后重跑通过）”区块。恢复为 flaky 的用例不使整轮退出码变为非零，真实失败仍返回非零。

平台侧 `qa/platform/server.py` 的 `baselines` 表新增 `flaky` 列（旧库启动时自动迁移），设为基线时记录该轮 flaky 数量；基线对比接口与页面在“基线差异”中展示基线 → 当前的 Flaky 数量变化。

## LLM 依赖故障注入

qa/conftest.py 的 Mock SSE 服务器支持 6 类故障脚本步骤（`Fault` 枚举），也可通过环境变量 `SIMPLECLI_MOCK_FAULT`（或 `agent` fixture 参数、`execute(fault=...)`）强制所有请求进入同一故障模式：

- 畸形 JSON 响应：SSE `data:` 帧无法解析（包括首帧即畸形、正文增量后畸形、工具调用增量后畸形）
- SSE 流中途断开：发送部分正文或部分工具调用增量后立即关闭连接
- 响应超时：服务端延迟超过客户端读超时或 Headless 截止时间
- 工具调用无限循环（`tool_loop`）：持续返回同一个 `read_file` 工具调用，直到客户端触发停滞检测并发出无工具收尾请求；另以脚本验证参数格式变化和正常推进场景
- HTTP 500 / 429：500 重试耗尽或恢复；429 带 `Retry-After` 头并验证等待
- 空 SSE 流：200 连接成功但无任何事件，或仅 `[DONE]`

qa/test_faultinjection.py 为每种模式编写 3 个 pytest 用例（共 18 个），断言客户端报错清晰、不崩溃、不误执行工具，并按预期触发重试、退避和重复调用检测。

    target/qa-env/Scripts/python.exe -m pytest qa/test_faultinjection.py -q

## 代码覆盖率（JaCoCo）

根 pom.xml 的 `jacoco-maven-plugin` 在 `initialize` 附加 agent、在 `test` 阶段输出报告，不绑定 `check` 门禁。项目默认 `skipTests=true`，本地统计需显式运行：

    mvn test -DskipTests=false

报告输出在各模块 `target/site/jacoco/index.html`，CI 的 `agent-qa.yml` 在测试步骤后上传 `agent-qa-jacoco-<os>` artifact。

核心模块行覆盖率（2026-12-29 本地 Windows / JDK 23 执行 `mvn clean test -DskipTests=false -Dmaven.test.failure.ignore=true`，JaCoCo 0.8.13 生成报告）：

| 模块 | 行覆盖率（覆盖/总行） | 分支覆盖率（覆盖/总分支） |
|---|---:|---:|
| simple-agent-core | 28.16%（78/277） | 15.31%（30/196） |
| simple-coding-agent | 70.45%（21026/29846） | 58.16%（10934/18799） |
| 两模块合计 | 70.06%（21104/30123） | 57.72%（10964/18995） |

核心模块行覆盖率：simple-agent-core 28.16%，simple-coding-agent 70.45%。

`simple-agent-core` 低于 40%，未覆盖的关键类（按未覆盖行数排序）：

- `AgentExecutionKernel`：覆盖 32/101 行（31.7%，未覆盖 69 行），核心执行循环、输出投递监听、迭代准备与准入逻辑大多未覆盖
- `AgentBudget`：覆盖 32/79 行（40.5%，未覆盖 47 行），预算扣减、停滞窗口与退出原因分支未覆盖
- `ToolExecutionResult`：0/29 行（0%）
- `ToolActionKeys`：0/20 行（0%），工具调用签名归一化未覆盖
- `ContextRecoveryDecision`（0/4 行）及其内部类 `Action`（0/4 行）
- `ContextRecoveryTrigger`：0/3 行（0%）
- `ToolInvocation`：0/1 行（0%）

其余模块（simple-ai 64.40%、simple-tui 63.97%、simple-eval 35.64%）的报告同样输出在各模块 `target/site/jacoco/`。本地测试包含既有失败与错误（`-Dmaven.test.failure.ignore=true` 不阻断报告生成），本任务只记录覆盖率，不新增针对低覆盖类的测试。

## 真实模型批量评测

默认预览，以下命令不会调用模型。

    target/qa-env/Scripts/python.exe qa/model_batch.py --provider deepseek --model deepseek-flash --tasks t08 --budget 12 --runs 1

真实运行需在专用隔离环境中设置所选供应商的 DEEPSEEK_API_KEY 或 OPENCODE_GO_API_KEY，并显式追加 --execute。任务继承原题的自动审批策略，可写文件和执行命令。临时工作目录只隔离测试数据。首次建议使用 t08 单题。可选 t04 至 t23。预算限制每题每轮逻辑模型请求，供应商层的 HTTP 重试可能另计。

每批输出在 target/qa-model/时间戳。manifest.json 记录配置模型、任务指纹和 JAR 指纹，result.json 与 CSV 记录结果，progress 文件保留中断时已完成的样本。metrics.json 按有效运行计算通过率，单列缺失与无效，零有效样本的通过率为 null。总 Token 是已有记录的输入加输出。保留首次结果，关闭任务级自动重试。该目录含模型回答与工具日志，仅供本地分析。

离线测试的模型动作是预设的。要评价模型能否自主修复缺陷，应单独查看实际模型批次的结果和运行轨迹。

## 专项套件与 20 题真实评测

    target/qa-env/Scripts/python.exe qa/run.py --suite react
    target/qa-env/Scripts/python.exe qa/run.py --suite context
    target/qa-env/Scripts/python.exe qa/run.py --suite tree
    target/qa-env/Scripts/python.exe qa/live_six.py target/qa-model/glm-20-01 --dataset expanded

qa/specialty_cases.json 是 76 项原生专项清单。test_native.py 一次启动 Maven，读取本轮生成的 Surefire XML，将每条 Java 断言映射到一个 Pytest 结果。原生报告和 Maven 日志保存在报告目录 native-junit 中。真实模型命令默认预览，全量每题最多 12 次逻辑请求，共 240 次，需在服务器明确追加 --execute，且提供所选供应商的环境变量。原六题历史仍用 --dataset six（默认）；不同题集使用不同目录。真实模型通过率与 148 项离线通过率分开。首轮 20 题真实评测的原始汇总（有效 19、通过 16，84.2%）保存在 `qa/first-run/`，作为冻结证据不随后续离线优化改动。

## 20题首轮之后的质量改进

详见 [质量优化规格](QUALITY-SPEC.md)。t21/t23 的任务提示明确异常类型，隐藏测试保持原约定；首轮真实结果仍保留，后续新批次使用新版本。默认 Bash 命令启用 pipefail；Windows 命令建议直接运行 Maven 并显式检查退出码。Headless 有限请求预算的最后两次请求附加临时收尾提示，原预算上限与分类不变。

    target/qa-env/Scripts/python.exe -m pytest qa/check_quality.py qa/check_live.py qa/platform/check_platform.py -q --basetemp target/qa-quality-tmp

控制台新增“调度与告警”。选择离线套件、间隔分钟，保存并启用，新计划从当前时间加间隔开始。相同套件正在等待或运行时跳过；停机期间不逐次补跑。服务需持续运行才能调度，暂停计划不会取消已经入队批次。失败、异常和重启中断会产生可确认告警，历史导入不报警。仅绑定本机、无外部消息发送；真实模型不得设置定时任务。
