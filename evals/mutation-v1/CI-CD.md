# Simple CLI 评测 CI/CD 与服务器接入

工作流在 [.github/workflows/shop-mutation-eval.yml](../../.github/workflows/shop-mutation-eval.yml)。服务器上的交付物是评测 JAR、5 道题和商城示例代码。部署账号在自己的目录中运行评测，流水线完成后取回汇总报告。

## 运行流程

| 阶段 | 触发方式 | 执行内容 |
| --- | --- | --- |
| CI | PR、提交到 `master`、手动触发 | 在 GitHub 托管机器上运行两套 Harness 单测，打包 JAR，校验 20 个缺陷版本。全程无需模型密钥。 |
| 交付 | 在 GitHub 默认分支上手动触发且 CI 通过 | 把同一次 CI 的 JAR、题目和评分脚本装入 ZIP。经专用 SSH 账号传到服务器，校验 ZIP 和 JAR 的 SHA-256。 |
| 服务器校验 | 手动输入 `mode=preflight`，默认 | 用服务器的 Java 17 和 Maven 重新执行缺陷校验，返回 `metrics.md`、`metrics.json` 和版本指纹。 |
| 真实评测 | 手动输入 `mode=evaluate` | 服务器用 GLM-5.3-Flash 执行 5 题，每题一次。失败的基础设施请求单列，无自动重试。可以用 `test_review` 切换测试复核。 |

## 指标与通过条件

| 指标 | 流水线要求 | 已有参考值 |
| --- | --- | --- |
| Harness 单测 | 两套测试均实际执行，失败、报错和跳过均为 0 | 24/24 通过 |
| 缺陷校验 | 参考测试逐一检出 20 个缺陷，商城原有测试检出为 0 | 20/20，原有 8 个测试全通过 |
| 评测任务可交付 | 正确版本上的生成测试通过 5/5 个任务 | 两组均 5/5 |
| 评分完整性 | 20/20 个缺陷均评分，无法评分和待运行均为 0 | 两组均完整 |
| 缺陷检出率 | 真实评测至少 19/20，即 95% | A 和 B 均 20/20 |
| 模型成本 | 记录请求次数、输入 Token、输出 Token 和 Agent 累计耗时 | A 38 次、376,638 Token、566.3 秒。B 37 次、407,678 Token、716.8 秒。 |

95% 是该评测集的首版回归下限，采用已验证的历史成绩设定，可按后续回归数据调整。请求次数、Token 和累计耗时只做观测。参考时间来自先前的本地 A/B，并行运行，同机器和模型服务的资源波动会影响耗时。服务器 `preflight` 只衡量题库和交付健康情况，真实模型检出率来自 `evaluate`。

## 服务器目录与接入

- 部署目标由 GitHub 环境的 `SIMPLECLI_SSH_HOST` 指定，部署账号为 `simplecli-eval`。
- `/opt/simplecli-eval/tools/env.sh` 加载独立安装的 Temurin 17 和 Maven 3.9.14。工具安装脚本见 [server-tools.sh](server-tools.sh)。
- `/opt/simplecli-eval/bin/receive-release` 是专用 SSH 密钥允许调用的接收程序，源码见 [receive_release.sh](receive_release.sh)。它使用每次独立的 `/opt/simplecli-eval/releases/run-*` 目录，生成的测试及原始日志留在服务器。
- 工作流使用 GitHub 环境 `simplecli-server`，仅允许 `master` 部署。环境中需要 `SIMPLECLI_SSH_HOST`、`SIMPLECLI_SSH_KEY` 和 `SIMPLECLI_SSH_KNOWN_HOSTS`。使用专用部署密钥和经验证的主机公钥。[部署环境文档](https://docs.github.com/en/actions/how-tos/deploy/configure-and-manage-deployments/manage-environments) · [环境密钥文档](https://docs.github.com/en/actions/how-tos/write-workflows/choose-what-workflows-do/use-secrets)
- GitHub 工件保留 14 天，交付包保留 3 天。服务器的各次运行目录用于复盘，按实际磁盘空间管理。

## 第一次触发

1. 将代码和工作流通过项目正常流程合入 GitHub 默认分支 `master`。Actions 页面上选择 **Simple CLI 评测 CI/CD → Run workflow**。[手动触发工作流](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/manually-run-a-workflow)
2. 选 `mode=preflight`、`test_review=off`。查看两个任务的 Summary，下载 `*-ci` 和 `*-server` 工件，确认服务器返回的缺陷校验结果、评测 JAR 哈希和 CI 交付一致。
3. 确认要消耗 GLM 额度后，把仅包含模型密钥的一行文件配置在服务器账号的 `$HOME/.config/simplecli/GLM_API_KEY`，权限为 `0600`。从服务器安全输入，避免把密钥放入 Git、命令参数或聊天。再触发 `mode=evaluate`，流水线会输出是否达到 95%、通过题数和成本数据。

## 接入验证

2026-12-14 已通过专用 SSH 密钥把本地评测包交给服务器，并收到离线报告。服务器检出 20/20 个预设缺陷，本地两套 Harness 单测合计通过 24/24，两端报告的 JAR 哈希一致。Workflow 已通过 actionlint 检查，GitHub 的 `simplecli-server` 密钥与分支限制已配置。工作流文件合入远端 `master` 后即可从 Actions 手动启动。本轮服务器未调用真实模型。

首次试跑的报告存放在本地 `evals/out/mutation-v1/server-connect-20261214/`，后续 GitHub Actions 的报告随运行工件发布。

## 本地复核命令

在仓库根目录使用 PowerShell。若 Maven 缓存尚未预热，先参照 [Harness 操作说明](HARNESS-RUNBOOK.md)准备商城工程依赖。

~~~powershell
mvn.cmd -B package "-Dtest=AgentTaskContractContextTest,PromptAssemblerTest" "-DskipTests=false" "-Dsurefire.failIfNoSpecifiedTests=false"
$stamp = Get-Date -Format yyyyMMdd-HHmmss
$results = "evals/out/mutation-v1/ci-local-$stamp"
py -3 evals/mutation-v1/run.py --check-only --out "$results/calibration-run" --jobs 2
py -3 evals/mutation-v1/pipeline_metrics.py --mode ci --results "$results/calibration-run" --out "$results/metrics"
~~~

| 异常 | 检查内容 |
| --- | --- |
| GitHub 部署任务跳过 | 确认从默认分支手动触发，以及 CI 任务成功。 |
| SSH 或哈希校验失败 | 核对专用账号、主机公钥和同一工作流工件的校验值。 |
| 离线校验失败 | 先查看失败的缺陷 ID 文件夹里的 Maven 日志与 JUnit XML。 |
| 真实评测未达标 | 对照 `metrics.json` 的检查项，区分配置或模型接口问题和可运行测试的实际漏检。 |
