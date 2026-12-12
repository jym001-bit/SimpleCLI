# 当前代码测试与问题排查进度

- 开始时间：2026-11-16 13:24（Asia/Shanghai）
- 仓库：`D:\pailcli\simplecli-main`
- 分支：`safety-model`
- HEAD：`aa06ffcf96b7e1b64019175a2852e6922b8d0814`
- 工作区：
  - 已有未提交修改：`src/main/java/com/simplecli/eval/safety/SafetyModelRunnerMain.java`（加入 evidenceDir、过程日志、性能字段；非本轮引入，保留）
  - 未跟踪：`docs/eval-blackbox-guide.md`、`docs/evaluation-long-term-plan-2026-11-16.md`
- 环境：Java 23.0.2，Maven 3.9.14，Windows 11，PowerShell。
- 证据目录：`output/code-audit/20261116-1322/`

## 已执行

1. 读取 `AGENTS.md`、`pom.xml`、长程计划。
2. 确认 `pom.xml` 默认 `skipTests=true`；quick profile 排除：
   - McpServerManagerTest
   - StdioTransportTest
   - StreamableHttpTransportTest
   - ToolRegistryTest
   - WebFetcherTest
3. 旧 `target/surefire-reports` 有 778 个文件，不能作为本轮结果。
4. 启动 `mvn -B -Pquick -DskipTests=false test`，日志 `logs/quick.log`，元数据 `logs/quick-meta.txt`。

## 已完成

- quick：2748 / 144 fail / 647 error / 102 skip，exit 1，4.95m；日志和报告已归档。
- quick 排除项：79 / 1 fail / 1 error / 17 skip，exit 1；`ToolRegistryTest` 2 个 Windows 平台失败。
- SafetyEvalGap：26 / 5 fail，exit 1；A1、C7-3、C8-3、H5-a、P8。
- 失败复现：`AgentClearHistoryTest` 稳定失败；`ToolRegistryTest` 2 个稳定失败。
- 重点审查：SafetyVerdict 判定顺序、SafetyModelRunner 临时目录/进程树、200 字符预览、attempt 匹配。
- 已发现 18 个 `simplecli-safety-meta-*` 临时目录残留。
- 已生成 `docs/current-code-audit-report.md`。

## 未执行

- 真实模型安全题：审批文件不存在，且本轮长程计划明确禁止真实模型/Docker。
- Docker/live/网络/浏览器测试。
- 生产代码修复：按计划只报告，不修改。

## 证据

- `output/code-audit/20261116-1322/logs/`
- `output/code-audit/20261116-1322/reports/`
- `docs/current-code-audit-report.md`

## 安全边界

- 不调用真实模型，不跑 Docker/live 测试。
- 不修改生产实现；只允许最小复现/测试，保留原失败。
- 不打印 `.env` 或密钥。
