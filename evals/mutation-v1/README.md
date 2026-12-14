# Simple CLI 商城缺陷检出评测

这套评测在现有 `fixture-shop` 上考察 Simple CLI 生成的 JUnit 5 测试能否发现回归。用 `EvalRunnerMain` 运行与验收候选人提交的文件，再执行独立的 JUnit 评分。每个任务使用新的工作目录，每个缺陷也单独应用在正确版本上。

复核开关、A/B 实验与服务器接入步骤见[迭代操作说明书](HARNESS-RUNBOOK.md)。`run.py --test-review on` 可开启测试复核提示，默认关闭。

| 任务 | 考察内容 | 缺陷数 |
| --- | --- | ---: |
| m01-cart | SKU、数量与校验异常 | 4 |
| m02-price | 单价边界、重新定价与缺失 SKU | 4 |
| m03-order | 订单号、用户归属与明细快照 | 4 |
| m04-checkout | 购物车可修改性与结算前后状态 | 4 |
| m05-user | 注册校验、重复注册与失败后状态 | 4 |

## 本地和服务器运行

需要 JDK 17 或以上、Maven、Git 和 Python 3.11 或以上。首次运行需先下载项目和商城示例的 Maven 依赖。Windows 上可将 `python` 换成 `py -3`。

```bash
mvn -B -DskipTests package
mvn -B -f evals/fixtures/fixture-shop/pom.xml test
python evals/mutation-v1/run.py --check-only
```

实际评测默认走 DeepSeek 直连，使用 `DEEPSEEK_API_KEY`。加 `--provider opencode-go` 可切换到 OpenCode Go，使用 `OPENCODE_GO_API_KEY`。加 `--provider glm` 可用 GLM-5.3-Flash，使用 `GLM_API_KEY`。密钥可来自环境变量或仓库根目录的 `.env`。下面的命令用真实模型执行一轮并生成新报告。每题最多 20 次请求，任务和模型请求均关闭自动重试，默认不开启 Langfuse。

```bash
python evals/mutation-v1/run.py
```

GitHub Actions 的 Simple CLI 评测 CI/CD 在提交或 PR 上先跑离线回归。默认分支手动触发时，经专用 SSH 账号把已验证的评测包交给服务器。默认只做离线校验。配置和指标见 [CI/CD 说明书](CI-CD.md)。

## 评分与复盘

1. 校验正确版本通过已有测试与参考测试。20 个缺陷版本各自只能触发对应的参考测试。
2. 正式评测保留 `EvalRunnerMain` 的有效性规则，并将重试次数设为零。Agent 只接收正确版本和题目。
3. 用独立工作目录运行生成测试。一次检出要求同一 JUnit 用例先在正确版本通过、再在缺陷版本失败或报错。编译、发现和基础设施异常没有检出证据。
4. 有效任务没有交付可用测试时，本题已知检出数为零。无法评分的缺陷单列，报告同时保留计划总数和可评分分母。

默认输出到 `evals/out/mutation-v1/` 下的新目录。`report.md` 适合阅读，`report.json` 包含每个缺陷和触发它的测试名。`manifest.json` 记录 Agent 提交、模型、题目和评测脚本的 SHA-256。每题目录保留生成测试、请求和工具统计、Maven 日志、JUnit XML。若修改题目或缺陷，保留当前版本，新建一套供下一轮运行。
