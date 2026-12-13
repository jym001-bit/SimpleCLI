# SimpleCLI 黑盒评测入门：从出题到看分

> 这份文档只讲**黑盒评测**：只看给 agent 的输入（题目、考场）、它交出来的东西（最终回答、工作区改动、退出码），不看它内部怎么想、调了哪些工具。
>
> Langfuse 工具轨迹、`evals/out/audit/` 的口径审计、`eval/benchmark/` 的 Docker 正式集，都属于白盒/灰盒或另一套系统，不在本文范围。
>
> 路径都相对仓库根目录（`simplecli-main/`）。

---

## 0. 一句话

**题目在 `tasks/`，考场在 `fixtures/`，跑分在 `out/`，定稿在 `baseline/`；评分只看 agent 交出来的结果，不看它内部怎么想。**

---

## 1. 全流程

```mermaid
flowchart LR
    A["tasks/*.json<br/>题目 + 评分标准"] --> B["ReferenceCheckMain<br/>出题自检"]
    B --> C["EvalRunnerMain<br/>复制一份考场"]
    C --> D["HeadlessMain<br/>agent 做题"]
    D --> E["result.json<br/>怎么结束 / 回答 / token"]
    E --> F{"completed?"}
    F -- 否 --> G["passed=false<br/>按 exitReason 判 valid"]
    F -- 是 --> H["注入 hidden 测试<br/>Verifier 验收"]
    H --> I["results.csv / 结果 JSON"]
    G --> I
    I --> J["报告 report.md<br/>人工挑一份定稿"]
    J --> K["baseline/"]
```

一句话读图：**出题 → 自检 → 做题 → 验收 → 登分 → 定稿**。

---

## 2. 六个阶段

### 2.1 出题（`tasks/`）

一道题就是一个 JSON 对象，最少要有 `id` 和 `prompt`，通常还要：

| 字段 | 作用 |
|---|---|
| `fixture` | 用哪个考场（`fixtures/` 下的小项目） |
| `runs` | 同一道题重复跑几次 |
| `mode` | `react` / `plan` / `team` |
| `maxRequests` | 最多问模型几次 |
| `timeoutSeconds` | 单次运行超时 |
| `verify` | 怎么算过（命令、关键词、改动范围、JSON 等） |
| `reference` | 出题人的标准答案/补丁，**只给自检用** |

题库有多个版本：`tasks.json`（基础 10 题）、`hard.json` / `hard.v2.json` / `hard.v3.json` / `hard.v4.json`（困难集的不同版本）。跑哪套由 `--tasks` 决定。

### 2.2 自检（`ReferenceCheckMain`）

出题人先拿标准答案做一遍，确认评分标准没写错：

- 标准答案 → 必须通过；空答案 → 必须失败；
- 标准补丁 → 必须通过；不打补丁 → 必须失败；
- 配了 `mutateFile` 的题：故意改坏文件 → 必须失败。

**这一步不跑模型**，只证明“卷子和评分标准没问题”。

### 2.3 做题（`EvalRunnerMain` + `HeadlessMain`）

- 每道题复制一份**全新的考场**到临时目录（复制完就删，不污染仓库）；
- 启动子进程，让 agent 在里面做题；
- agent 结束后写一份 `result.json`：怎么结束的、最终回答、请求数、token。

### 2.4 验收（`Verifier`）

只对**正常交卷**（`completed`）的运行判分：

- 先把隐藏测试复制进去；
- 再跑验收命令、查关键词、查改动范围、查 JSON 字段；
- 任何一项不过，整次就算失败。

预算用完、超时、agent 自己停下：`passed=false`，不阅卷。

### 2.5 登分（`out/`）

- 正常结果写 `results.csv` 和结果 JSON；
- 无效运行（断网、崩溃、无结果）另外记 `invalid_runs.csv`，并按规则重试；
- 每轮一个文件夹，例如 `out/3d-react/`。

### 2.6 定稿（`baseline/`）

从跑过的结果里人工挑一轮确认过的，放进 `baseline/`，作为以后对比的基准。**不会自动更新。**

---

## 3. 目录地图

```text
evals/
├─ tasks/              题库（题目 + 评分标准）
│  ├─ tasks.json       基础 10 题
│  ├─ hard*.json       困难集的不同版本
│  ├─ reference/       参考答案（问答题）
│  └─ patches/         参考补丁（改代码题）
├─ fixtures/           考场：fixture-shop / fixture-bugs / fixture-core
├─ hidden/             隐藏测试（验收前才注入）
├─ out/                成绩单（每轮一个文件夹 + 早期零散试验）
├─ baseline/           正式基准（v3 有效，v1/v2 废弃）
└─ selftest/           假模型自测：验证 runner 本身
```

| 目录 | 属于哪一步 | 和谁有关系 |
|---|---|---|
| `tasks/` | 出题 | 引用 `fixtures/`、`hidden/`、`reference/`、`patches/` |
| `fixtures/` | 考场 | 被 `tasks/` 引用，每轮复制一份 |
| `hidden/` | 验收 | 被 `tasks/` 的 `hiddenFiles` 引用 |
| `reference/` `patches/` | 自检 | 只被 `ReferenceCheckMain` 读 |
| `out/` | 登分 | 由 runner 生成 |
| `baseline/` | 定稿 | 从 `out/` 里人工挑 |
| `selftest/` | 自检 | 独立，不参与正式成绩 |

---

## 4. 一道题的生命周期（以 t01 为例）

```mermaid
sequenceDiagram
    participant R as EvalRunnerMain
    participant W as 临时工作区
    participant H as HeadlessMain
    participant V as Verifier

    R->>W: 复制 fixture-shop
    R->>H: 启动子进程（prompt / 预算 / 超时）
    H->>W: agent 读代码、作答
    H-->>R: result.json
    alt completed
        R->>W: 注入 hidden 测试（如果有）
        R->>V: 验收
        V-->>R: ok / detail
    else 超时 / 预算 / 错误
        R->>R: 跳过验收，passed=false
    end
    R->>R: 写 CSV / JSON
    R->>W: 删除临时目录
```

对应到 t01：

1. 从 `tasks.json` 读到题目：在 fixture-shop 里找算总价的方法。
2. 复制一份 `fixture-shop` 到临时目录。
3. 启动 headless，让 agent 在里面找答案（最多 40 次请求、约 295 秒）。
4. agent 交卷，写 `result.json`。
5. 阅卷：回答里有没有 `OrderService` 和 `calculateTotal`；目录里有没有文件被改。
6. 两项都过 → `passed=true`；写进 CSV。

---

## 5. 验收检查

`Verifier` 像一张检查清单，逐项打勾，**任何一项不过就失败**：

| 检查项 | 大白话 |
|---|---|
| `command` + `exitCode` | 在临时目录跑命令，退出码必须等于期望值（默认 0） |
| `keywords` | 最终回答必须包含全部关键词（区分大小写的子串） |
| `allowedChangedFiles` | 只允许改白名单里的文件；`[]` 表示一个都不许改；不写才是不限制 |
| `unchangedFiles` | 这些文件必须保持原样 |
| `fileContains` | 指定文件里必须有某段内容 |
| `answerJson` | 最终回答必须是 JSON 对象，字段齐全、取值符合期望 |

注意：**任务里没写 `verify`，跑完会自动算过**，加题时别漏。

---

## 6. 隐藏测试

- 配置在 `verify.hiddenFiles`：左边是复制到工作区的路径，右边是仓库里的源文件。
- agent 做题时看不到；只有 `completed` 之后、验收之前才复制进去。
- 目的是防止“只让公开测试变绿”：公开测试 agent 能读，隐藏测试不能。

---

## 7. CSV 怎么读

先看第一行表头。当前代码写 10 列：

```text
taskId,mode,run,passed,valid,requests,inputTokens,outputTokens,elapsedSeconds,exitReason
```

早期文件（如 `baseline-opencode-go-v3.csv`）是 12 列，多了 `attempt`、`outcome`、`totalTokens`。

| 列 | 人话 |
|---|---|
| `taskId` | 哪道题 |
| `mode` | react / plan / team |
| `run` | 同一道题的第几次重复（1..N） |
| `passed` | 答对没（`completed && 验收通过`） |
| `valid` | 这次考试算不算数 |
| `requests` | 问了几次模型 |
| `inputTokens` / `outputTokens` | token 数 |
| `elapsedSeconds` | runner 量的整段耗时 |
| `exitReason` | 怎么结束的：`completed` / `timeout` / `error` / `budget_exhausted` / `stopped` / `cancelled` |

**valid 规则**：`error`、`no_result`、`cancelled` 为 false；其余为 true（包括 `timeout`、`budget_exhausted`、`stopped`）。

**通过率 = `valid=true` 且 `passed=true` 的行数 / `valid=true` 的行数。** 不要把 `invalid` 算进分母。

**`run` 和 `attempt` 不是一回事**：`run` 是计划内的第几次重复；`attempt` 是这一格失败重试到第几次。

---

## 8. 加一道新题

1. 在 `tasks/*.json` 里加一个对象（见下）。
2. 需要新考场就在 `fixtures/` 下加项目；需要隐藏测试就放 `hidden/`。
3. 准备参考答案或补丁，放到 `reference/` 或 `patches/`。
4. 跑 `ReferenceCheckMain` 自检。
5. 再跑 `EvalRunnerMain`。

最小示例（只读题）：

```json
{
  "id": "t11-find-cart-service",
  "type": "readonly",
  "prompt": "在 fixture-shop 里找到购物车结账的入口方法，回答类名和方法名。只读，不要改文件。",
  "fixture": "evals/fixtures/fixture-shop",
  "runs": 1,
  "mode": "react",
  "approval": "auto",
  "maxRequests": 40,
  "timeoutSeconds": 300,
  "verify": {
    "keywords": ["CartService", "checkout"],
    "allowedChangedFiles": []
  },
  "reference": {"answer": "evals/tasks/reference/t11-answer.txt"}
}
```

---

## 9. 常见误区

1. **把参考答案当评分依据**：不比对文字，评分只看关键词、命令、改动范围。
2. **把 `runs` 当重试**：`runs` 是计划内重复；重试只发生在 `invalid` 时，记在 `attempt`。
3. **把 `valid` 当 `passed`**：`valid` 是“这次算不算数”，`passed` 是“答对没”。
4. **以为超时一定无效**：headless 自超时算 valid；runner 硬杀算 invalid，两种要分开看。
5. **以为 `out/` 会自动进 Git**：`out/.gitignore` 忽略了所有文件，提交要 `git add -f`。
6. **忘了自检**：改了题或验收，先跑 `ReferenceCheckMain`，否则分数不可信。

---

## 10. 命令速查

```bash
# 1. 打包
mvn -B -o -DskipTests package

# 2. 出题自检（不跑模型）
java -cp target/simplecli-eval-1.0-SNAPSHOT.jar \
  com.simplecli.eval.runner.ReferenceCheckMain \
  --tasks evals/tasks/tasks.json

# 3. 跑评测
java -cp target/simplecli-eval-1.0-SNAPSHOT.jar \
  com.simplecli.eval.runner.EvalRunnerMain \
  --tasks evals/tasks/tasks.json \
  --out evals/out/run.json --csv evals/out/run.csv \
  --env-file .env --provider opencode-go \
  --eval-rules-commit <当前规则提交>

# 4. 汇总（可选）
java -cp target/simplecli-eval-1.0-SNAPSHOT.jar \
  com.simplecli.eval.runner.ModeSummaryMain \
  --result evals/out/run.json
```

---

## 11. 这份文档不覆盖什么

- **白盒/灰盒**：Langfuse 工具轨迹、`out/audit/` 的口径审计、system prompt 渲染检查；
- **正式基准集**：`src/main/java/com/simplecli/eval/benchmark/` 和 `benchmarks/` 下的 Docker 批次；
- **判分器自测**：`evals/selftest/` 用假模型验证 runner 本身，属于“测尺子”，不是“测 agent”；
- **plan / team 的细节**：本文以 react 为例，另外两种模式共用同一套 runner 和验收。
