# 24 题商业回归测试生成评测

配置见 `suite.json`，每题的五个变异见 `mutants.json`。四个领域各 6 题，16 题为开发集，8 题为留出集。每个变异改变一个行为点。参考测试、变异描述和评分数据与 Agent 收到的任务项目分开。每题只向 Agent 提供该题的生产类、已有公开测试和 Maven 配置。

## 评分与实验设计

- 首先用正确版本跑 24 个公开测试和 120 个参考测试。每个变异都必须保持该题的公开测试通过，并让指定的参考测试失败。
- 在一个批次内锁定同一 Harness 和 OpenCode Go 模型。支持 Simple CLI 配 DeepSeek V4.1 Flash，也支持服务器 Claude Code 配 GLM-5.3。A 关闭测试复核，B 开启同一段提示。每题每组 3 次，预先固定次序并交替安排 A/B。先跑开发集，再跑留出集。
- 每组 72 次任务和 360 次预设缺陷评分。生成的测试先在正确版本实际执行。只有同一组 JUnit 用例在变异版本失败才计为检出。
- 报告分开记录漏检、没有可用测试、无法评分和待运行。百分比以已经可评分的缺陷机会为分母，汇总同时列出计划分母。成对增减按相同题目、缺陷和重复编号计算。
- Simple CLI 通过 EvalRunnerMain 执行，Claude Code 从每题独立工作目录非交互执行，两者复用独立 Java 编译与 JUnit 判分。评测只使用 OpenCode Go，遇到供应商拒绝时保留记录并暂停，公开报告不包含交互正文或密钥。
- Claude Code 在服务器的评测账号下使用独立配置目录。允许读题目、编辑该题指定的测试文件，以及执行题目给定的离线 Maven 命令。会话轮数由 Claude Code 报告，Token 统计包含普通输入、缓存读取及创建和模型输出。批次记录 Claude 版本与二进制哈希。

## 服务器流水线

从 GitHub 仓库默认分支手动触发 [大规模缺陷检出 A/B](../../.github/workflows/business-mutation-campaign.yml) 工作流。

| 操作 | 参数 | 结果 |
| --- | --- | --- |
| 开始 | `start`，题集为 `business-v2`，重复次数为 `3`，选择 `stack` 并填写新的批次编号 | `simplecli-deepseek` 与 `claude-glm53` 分别使用对应的 Harness 和模型。专用账号在服务器后台启动。 |
| 查询 | `status`，沿用批次编号 | 下载当前的 `report.md`、`report.json` 和 `per-defect.csv`，不会发起模型请求。 |
| 续跑 | `resume`，沿用批次编号 | 使用原发布包和原评测配置。服务器保留已完成的样本和已拿到的模型结果，继续未完成的评分。 |

评测进程不随 GitHub Job 退出而停止。服务器数据保留在 `/opt/simplecli-eval/campaigns/<批次编号>/`。同一批次锁定套件、模型、JAR、评分器指纹和每题重复次数。请求已启动但缺少最终记录时，保留此条并计为无法评分。配额拒绝的尝试留档，收到额度恢复的确认后可以用原编号续跑。

## 本地无模型验证

在仓库根目录使用 Python 3.11 或以上和 JDK 17 或以上。下面的命令会下载经过固定 SHA-256 检查的 JUnit 启动器，且不会调用模型。

~~~bash
python -m unittest discover -s evals/mutation-v2 -p 'test_campaign.py'
mvn -B -DskipTests package
python evals/mutation-v2/campaign.py --suite evals/mutation-v2/suite.json \
  --state evals/out/mutation-v2/local-check --check-only --calibration-jobs 4
~~~
