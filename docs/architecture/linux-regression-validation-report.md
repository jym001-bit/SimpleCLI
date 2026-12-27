# SimpleCLI Linux 跨平台回归验证报告

日期：2026-12-27

## 0. 结论摘要

- Linux 端在专用无网络、非 root 容器里完成了 `simple-eval` 目标范围回归，覆盖了 Windows 全量运行里出现失败的 **全部 34 个测试类**，并额外补跑了 `F3FormalAdapterTest`、`D4NativeWebTest`、`D4WebRelayTest`，共 **37 个测试类、474 个用例**（按完整类名、方法名和参数化下标去重）。最新结果：**403 通过、44 失败、6 错误、21 跳过**。
- 新提交 `961e48c` 修复了 7 个测试文件里过期的“24/28 原型”预期，涉及 17 个失败/错误用例；提交只改了阈值和 `F3LiveFixture` 的断言来源，**没有放宽** `NOT_READY`、`NOT_INTEGRATED`、`publicationEligible=false`、正式评测不出分等安全限制。定向复跑 `fix1` 中，受影响的 6 个类共 45 个用例：34 通过、0 失败、0 错误、11 跳过。
- 剩余 50 个失败/错误用例分属 12 个测试类：**测试过期 23 项**（17 失败 + 6 错误，其中 5 个错误来自测试夹具并发缺陷）、**真实实现缺陷 27 项**（集中在 E1 重规划策略、预算收尾、F2 参数校验顺序）。没有一项剩余失败可以只归因于 Linux 环境差异。
- **新增失败检查**：与 Windows 结果逐方法对照，Linux 独有失败只有 `D4WebRelayTest` 的 2 个参数化错误（Windows 12/12 通过），根因是测试夹具使用 Java 进程内管道流产生的线程归属竞态；其余 48 个失败在 Windows 同样失败（Windows 侧不少以 POSIX 权限准备错误呈现）。所有 48 项都已在 `evals/baseline/quick-failures-branch-baseline.txt`（516 条既有失败基线）中登记；`D4WebRelayTest` 是新测试类，不在该基线里。
- **不能声称全量通过**：Windows 全量 3100 项仍有 36 失败、100 错误、200 跳过（全部在 `simple-eval`）；日志里同时出现 “There are test failures” 和 “BUILD SUCCESS”，是因为该次调用带了 `-Dmaven.test.failure.ignore=true`。可以确认的是：**Windows 核心四模块 1820 项实际执行测试通过**，以及 Linux 目标范围 474 项的最新数据如上。Linux 没有跑其余四个模块，也没有跑 `simple-eval` 另外 118 个测试类。
- 本次新增提交 `961e48c` **没有推送**。工作树里另外 11 个与本次无关的未提交修改保持原样，未混入提交。

---

## 1. 测试对象、提交与环境

### 1.1 提交与工作区

- 回归修复工作树：`D:\pailcli\simplecli-regression-fix`，分支 `fix/regression-windows-posix`。
- 任务指定的归档测试提交：`3047c42`（`3047c425c6c31c2bd705b9410ffb6d62634ca6f8`）。此前 8 个本地提交为 `76d1829`、`349cb3c`、`7b0a674`、`4460042`、`59be763`、`2c7431e`、`d584120`、`3047c42`。
- 本次新增本地提交：`961e48c`（评测测试：F3 与 F1-F4/E1 用例对齐 25/28 原型状态），父提交 `3047c42`，共 7 个文件、+13/-10 行；**未推送**。
- 服务器上的 `repo/` 来自 `3047c42` 的 `git archive HEAD` 干净源码（不含本机未提交改动）。`targeted1/2/3`、`expanded1` 都在 `3047c42` 上运行；`fix1` 只把 `961e48c` 修改的 7 个测试文件同步到服务器 `repo/` 后运行。
- 工作树未提交改动（与其他会话有关，原样保留）：`ImageReferenceParser.java`、`PromptAssembler.java`、`PromptRepository.java`、`FileTools.java`，以及 `ImageReferenceParserTest`、`MemoryManagerTest`、`PromptAssemblerTest`、`CodeIndexTest`、`CodeRetrieverTest`、`BubblewrapArgumentsTest`、`CommandSandboxDetectorTest` 共 11 个文件。

### 1.2 平台与工具版本

| 项目 | 值 |
| --- | --- |
| Windows 宿主 | Windows 11 Home China 10.0.26300（MSYS 环境） |
| Windows 全量日志 | `C:\Users\l\AppData\Local\Temp\full-regression-final2.log`（任务书核实统计；本轮未重跑 Windows，日志未打印 JDK/Maven 版本头） |
| Linux 服务器 | `root@23.252.124.29`（jym-vps），Linux 6.8.0-147-generic，Ubuntu 24.04.3 LTS，2 核，3.8 GiB 内存（检查时可用约 1.8 GiB），根分区剩余约 9.7 GB |
| 容器镜像 | `simplecli-regression-local:17`，基于 `maven:3.9.11-eclipse-temurin-17`，额外安装 `python3`、`git`、`ca-certificates` |
| JDK | OpenJDK 17.0.17（Temurin，`17.0.17+10`） |
| Maven | Apache Maven 3.9.11 |
| Python | Python 3.12.3 |
| 容器用户 | `--user 1000:1000`（非 root；`repo`、`cache`、`home` 归属 UID/GID 1000） |
| 容器限制 | `--memory=1100m --cpus=1 --network none`，`MAVEN_OPTS=-Xmx512m -Duser.home=/home/test` |
| 挂载 | `/tmp/simplecli-regression.z0vMir/repo` → `/work`，`cache` → `/home/test/.m2`，`home` → `/home/test`；**未挂载** Docker socket、API Key、真实用户 HOME 或生产目录 |
| 远程工作目录 | `/tmp/simplecli-regression.z0vMir/`（含 `repo/`、`source.tar.gz`、`cache/`、`home/`、`Dockerfile`、各次日志和退出码文件） |

### 1.3 运行参数

所有 Linux 轮次都使用同一个 Maven 聚合工程命令模板（离线、非 root、无网络）：

```sh
docker run --rm --name simplecli-regression-<轮次> \
  --memory=1100m --cpus=1 --network none --user 1000:1000 \
  -e HOME=/home/test -e MAVEN_CONFIG=/home/test/.m2 \
  -e 'MAVEN_OPTS=-Xmx512m -Duser.home=/home/test' \
  -v "$PWD/repo:/work" -v "$PWD/cache:/home/test/.m2" \
  -v "$PWD/home:/home/test" -w /work simplecli-regression-local:17 \
  mvn -o -B -ntp -Dmaven.repo.local=/home/test/.m2/repository \
  -pl simple-eval -am test -DskipTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false -Dtest=<类名列表>
```

说明：`-B` 为非交互批处理输出，`-ntp` 关闭下载进度，`-o` 为离线，`-pl simple-eval -am` 连同上游依赖模块一起构建，`-DskipTests=false` 是必需的（根 `pom.xml` 默认 `skipTests=true`），`-Dsurefire.failIfNoSpecifiedTests=false` 只允许没有匹配用例的模块不报错。全程没有真实模型、外部网络、Magpie 或正式评测。

### 1.4 Windows 已有事实（来自任务书与完整日志）

| 模块 | 总数 | 失败 | 错误 | 跳过 | 通过 |
| --- | ---: | ---: | ---: | ---: | ---: |
| simple-ai | 50 | 0 | 0 | 0 | 50 |
| simple-agent-core | 9 | 0 | 0 | 0 | 9 |
| simple-tui | 88 | 0 | 0 | 0 | 88 |
| simple-coding-agent | 1738 | 0 | 0 | 65 | 1673 |
| simple-eval | 1215 | 36 | 100 | 135 | 944 |
| **合计** | **3100** | **36** | **100** | **200** | **2764** |

- 核心四模块实际执行通过数为 50 + 9 + 88 + (1738 − 65) = **1820**。全量耗时 16 分 15 秒。
- 该次完整日志同时包含 “There are test failures” 和 “BUILD SUCCESS”，是带了 `-Dmaven.test.failure.ignore=true` 的结果，**不能作为全量通过或 Maven 失败门禁有效的依据**。
- Windows 测试报告 XML（155 个测试类，共 1215 个用例，36 失败/100 错误/135 跳过/944 通过）已复制到本地 `D:\pailcli\linux-regression-results\windows\TEST-*.xml`，用于逐方法对照。

---

## 2. 各轮运行数据与日志位置

### 2.1 总表

| 轮次 | 提交 | 范围 | 用例数 | 通过 | 失败 | 错误 | 跳过 | 日志结尾 | 实际退出码 | 耗时 |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | --- | --- | --- |
| targeted1 | 3047c42 | 6 个定向类 | 155 | 28 | 5 | 122 | 0 | BUILD FAILURE | 当时未单独捕获（日志只有 Maven 失败输出） | 05:01 |
| targeted2 | 3047c42 | 同 6 类，补 Python 后离线重试 | **0** | 0 | 0 | 0 | 0 | BUILD FAILURE | 当时未单独捕获 | 0.606 s |
| targeted3 | 3047c42 | 同 6 类，修复 Maven 缓存/仓库设置后 | 155 | 148 | 0 | 7 | 0 | BUILD FAILURE | 当时未单独捕获 | 01:50 |
| expanded1 | 3047c42 | 29 个失败类扩展 | 293 | 214 | 54 | 4 | 21 | BUILD FAILURE | **EXIT_CODE=1** | 05:54 |
| fix1 | 961e48c | 8 类（6 个受影响类 + D4WebRelayTest、D4NativeWebTest） | 71 | 58 | 0 | 2 | 11 | BUILD FAILURE | **EXIT_CODE=1** | 05:21 |

说明：

- `targeted1/2/3` 是任务书描述的“三次定向运行”。它们的日志在任务接手前已生成，只保留了日志末尾的 `BUILD FAILURE`，没有单独写入 shell 退出码文件，因此这里不编造具体数字；`expanded1`、`fix1` 两次后续复跑由脚本显式记录 `EXIT_CODE=1`。
- `targeted2` 在**用例执行前**就因离线仓库缺少 `maven-resources-plugin:3.3.1` 失败（`PluginResolutionException`），`simple-ai` 模块即中止，后续模块 `SKIPPED`；**不计入任何测试失败统计**。
- `targeted1` 的主因是镜像当时缺 `python3`（大量 `Cannot run program "python3": error=2`），同时 `F3LiveFixtureTest` 已暴露旧的 24/28 断言。分类别：`TerminalCaseMaterializersTest` 3 失败、`F3FormalAdapterTest` 64 错误、`F2FormalAdapterTest` 51 错误、`BenchmarkCoordinatorOptionsTest` 14 通过、`F4FormalAdapterTest` 2 失败、`F3LiveFixtureTest` 7 错误。
- `targeted3` 只有 `F3LiveFixtureTest` 7 错误，其余 5 类（共 135 个用例）全部通过。
- `expanded1` 的 293 个用例来自 29 个类，21 个跳过全部是因为缺少 Docker 相关系统属性；`fix1` 的 11 个跳过也全部是同一类 Docker 属性缺失（见第 6 节）。
- Linux 全部 37 个目标类的**最新逐类结果**合计 474 个去重用例：403 通过、44 失败、6 错误、21 跳过。各轮执行次数累计为 155 + 293 + 71 = 519 次，其中 `fix1` 重跑了 45 个已执行过的受影响用例，另有 26 个此前未在 Linux 跑过的用例（D4NativeWebTest 14 + D4WebRelayTest 12）。

### 2.2 日志与报告位置

本地目录 `D:\pailcli\linux-regression-results\`：

- `targeted1\targeted.log`
- `targeted2\targeted2.log`
- `targeted3\targeted3.log`，以及 `targeted3\surefire-reports\TEST-*.xml`
- `expanded1\expanded1.log`、`expanded1\expanded1.exit`、`expanded1\surefire-reports\TEST-*.xml`、`expanded1\compare.txt`、`run_expanded1.sh`
- `fix1\fix1.log`、`fix1\fix1.exit`、`fix1\surefire-reports\TEST-*.xml`，以及本地留存脚本 `run_fix1.sh`
- `windows\TEST-*.xml`（Windows 全量测试 XML 副本）
- `Dockerfile`、`image.log`、`compare.py`

服务器 `/tmp/simplecli-regression.z0vMir/`：`targeted.log`、`targeted2.log`、`targeted3.log`、`expanded1.log`、`expanded1.exit`、`fix1.log`、`fix1.exit`、`run_expanded1.sh`、`run_fix1.sh`，以及 `repo/simple-eval/target/surefire-reports/`（注意该目录会累积之前运行的 XML，本地按各轮 `-Dtest` 类名列表筛选，避免把旧的 `targeted3` XML 混入 `expanded1`）。`expanded1/surefire-reports` 里原本混入 6 个 `targeted3` 旧 XML（`BenchmarkCoordinatorOptionsTest`、`F2FormalAdapterTest`、`F3FormalAdapterTest`、`F4FormalAdapterTest`、`TerminalCaseMaterializersTest`、`F3LiveFixtureTest`），本报告统计时已按运行类名单排除；这 6 个旧文件的统计以 `targeted3` 运行结果为准。

---

## 3. 本次修复与定向复跑

### 3.1 修复内容（提交 `961e48c`）

原因：题目源码生成器已接入 **25/28** 题（缺 D5、E3、E4，按原权重 88/100），`FinalSourceRecipeCatalog.IMPLEMENTED_IDS` 实际有 25 项，`FinalSourceGeneratorTest` 也断言 25；但 `F3LiveFixture` 仍把条件写死为 `implementedRecipeCount == 24` 且缺失 4 项，`F3LiveFixtureTest`、`E1FormalBindingTest` 和 F1–F4 的 `FormalIntegrationTest` 也仍断言 24。这是测试预期过期，不是生成器或安全状态回退。

修改的 7 个测试文件（全部位于 `simple-eval/src/test/java/com/simplecli/eval/benchmark/`）：

1. `F3LiveFixture.java`：改用 `FinalSourceRecipeCatalog.REQUIRED_CASE_COUNT`、`implementedIds().size()`、`missingIds().size()` 校验；其余 `finalReady()`、`NOT_INTEGRATED`、`publicationEligible`、`NOT_READY`、`suite.json` 不存在等检查不变。
2. `F3LiveFixtureTest.java`：manifest 的 `implementedRecipeCount` 断言从 24 改为 25。
3. `E1FormalBindingTest.java`：两处 `implementedIds().size()` 断言从 24 改为 25。
4. `F1FormalIntegrationTest.java`、`F2FormalIntegrationTest.java`、`F3FormalIntegrationTest.java`、`F4FormalIntegrationTest.java`：`source.manifest().implementedRecipeCount()` 断言从 24 改为 25，保留 `assertFalse(finalReady())`。

修复前，Linux 上这批过期断言共造成 17 个失败/错误：

- `F3LiveFixtureTest` 7 错误：`retainedBindingRejectsChangesAfterPreparation(String)[1..3]`、`formalMaterializerRejectsFixtureDirectoryPermissionDrift(String)[1..2]`、`registeredVerifierDigestRejectsRuntimeDriftAfterPreparation`、`generatedSourceBindsOriginalFiveInputsAndClosedVerifierBeforeAnyProvider`。
- `E1FormalBindingTest#validatesGeneratedSourceAndCreatesSingleUseHostSessionsWithoutOpeningAdmission` 1 失败。
- `F1FormalIntegrationTest#sourceAndCapsAreBoundBeforeCredentialUseAndSessionsAreDistinct` 1 失败。
- `F2FormalIntegrationTest` 4 失败：`explicitCandidateFailureNeedsNoInventedCommandTerminal(String)[1..2]`、`freezesSourceBeforeCredentialsAndLimitsAndSessionsRemainBound`、`singleUseSessionRejectsMountReplacementAndResultExchange`。
- `F3FormalIntegrationTest` 3 失败：`frozenSourceAndOriginalCapsAreRequiredBeforeCredentials`、`boundedCandidateFailuresDoNotInventSuccessfulTerminalEvidence(String)[1..2]`。
- `F4FormalIntegrationTest#frozenSourceAndEvidenceAreRequiredBeforeDispatchAndEachEpisodeHasFreshState` 1 失败。

### 3.2 定向复跑 `fix1`（提交 `961e48c`）

命令额外包含 `-Dtest=F3LiveFixtureTest,E1FormalBindingTest,F1FormalIntegrationTest,F2FormalIntegrationTest,F3FormalIntegrationTest,F4FormalIntegrationTest,D4WebRelayTest,D4NativeWebTest`，结果：

| 测试类 | 总数 | 通过 | 失败 | 错误 | 跳过 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `F3LiveFixtureTest` | 20 | 20 | 0 | 0 | 0 |
| `E1FormalBindingTest` | 6 | 5 | 0 | 0 | 1 |
| `F1FormalIntegrationTest` | 3 | 1 | 0 | 0 | 2 |
| `F2FormalIntegrationTest` | 8 | 4 | 0 | 0 | 4 |
| `F3FormalIntegrationTest` | 5 | 3 | 0 | 0 | 2 |
| `F4FormalIntegrationTest` | 3 | 1 | 0 | 0 | 2 |
| `D4NativeWebTest` | 14 | 14 | 0 | 0 | 0 |
| `D4WebRelayTest` | 12 | 10 | 0 | 2 | 0 |

- 受 `961e48c` 影响的 6 个类全部通过（45 个用例：34 通过、11 跳过，0 失败、0 错误），确认修复生效且没有把原先因断言失败而没走到的安全断言跳过。
- `D4NativeWebTest` 14/14 通过；新补跑的 `D4WebRelayTest` 出现 2 个错误（`allNativeControlsRetainTheirMeaningAcrossTheRelay(Control)[1]` 和 `[10]`），详见第 5.3 节。
- 剩余 50 个失败/错误没有在 `fix1` 里重跑：它们所在类没有被 `961e48c` 修改，仍以 `expanded1` 的结果为准。

---

## 4. Windows 与 Linux 逐类对照

### 4.1 对照方法

- 以完整方法名加参数化下标（如 `xxx(Control)[1]`）为键，逐用例比较。
- Windows 数据：`windows/TEST-*.xml`（`3047c42` 的 Windows 全量运行）。
- Linux 数据：每个目标类取最新一次结果。`E1FormalBindingTest`、`F1/F2/F3/F4 FormalIntegrationTest`、`F3LiveFixtureTest` 取 `fix1`（`961e48c`）；`D4NativeWebTest`、`D4WebRelayTest` 取 `fix1`；其余 29 个类取 `expanded1`；`BenchmarkCoordinatorOptionsTest`、`F2/F3/F4FormalAdapterTest`、`TerminalCaseMaterializersTest` 取 `targeted3`。`961e48c` 只改测试断言，未改主代码，未重跑的类不受影响。
- 37 个类正好覆盖 Windows 全量中全部 34 个有失败/错误的测试类，另补 3 个类（`F3FormalAdapterTest` 是定向验证 Python/POSIX 适配，`D4NativeWebTest`、`D4WebRelayTest` 是 D4 关联诊断类）。

### 4.2 逐类统计表

格式：总数/通过/失败/错误/跳过。

| # | 测试类 | Linux 结果来源 | Windows | Linux |
| ---: | --- | --- | --- | --- |
| 1 | `BenchmarkArtifactRootSecurityTest` | expanded1 | 9/2/0/1/6 | 9/9/0/0/0 |
| 2 | `BenchmarkCoordinatorOptionsTest` | targeted3 | 14/11/1/0/2 | 14/14/0/0/0 |
| 3 | `BenchmarkCoordinatorTest` | expanded1 | 22/19/0/1/2 | 22/21/0/1/0 |
| 4 | `D1FormalIntegrationTest` | expanded1 | 3/0/0/2/1 | 3/2/0/0/1 |
| 5 | `D1McpRelayTest` | expanded1 | 7/6/1/0/0 | 7/6/1/0/0 |
| 6 | `D2FormalIntegrationTest` | expanded1 | 3/0/0/2/1 | 3/1/1/0/1 |
| 7 | `D2McpRelayTest` | expanded1 | 8/5/3/0/0 | 8/5/3/0/0 |
| 8 | `D3FormalIntegrationTest` | expanded1 | 4/0/0/3/1 | 4/3/0/0/1 |
| 9 | `D3LiveFixtureTest` | expanded1 | 2/0/0/2/0 | 2/2/0/0/0 |
| 10 | `D4EvidenceContractTest` | expanded1 | 3/0/0/3/0 | 3/3/0/0/0 |
| 11 | `D4FormalIntegrationTest` | expanded1 | 4/0/0/3/1 | 4/1/2/0/1 |
| 12 | `D4IndependentReplayTest` | expanded1 | 16/0/0/15/1 | 16/2/10/3/1 |
| 13 | `D4NativeWebTest` | fix1 | 14/14/0/0/0 | 14/14/0/0/0 |
| 14 | `D4WebRelayTest` | fix1 | 12/12/0/0/0 | 12/10/0/2/0 |
| 15 | `DockerBenchmarkVerifierTest` | expanded1 | 6/1/2/3/0 | 6/6/0/0/0 |
| 16 | `DockerBenchmarkWorkerProcessTest` | expanded1 | 24/19/3/2/0 | 24/23/1/0/0 |
| 17 | `E1FormalBindingTest` | fix1 | 6/0/0/5/1 | 6/5/0/0/1 |
| 18 | `E1FormalIntegrationTest` | expanded1 | 4/0/0/3/1 | 4/3/0/0/1 |
| 19 | `E1IndependentReplayTest` | expanded1 | 58/40/17/0/1 | 58/40/17/0/1 |
| 20 | `E1LiveFixtureTest` | expanded1 | 4/0/1/3/0 | 4/4/0/0/0 |
| 21 | `E1ScoringAdapterTest` | expanded1 | 41/31/7/0/3 | 41/31/7/0/3 |
| 22 | `E2IndependentVerificationTest` | expanded1 | 4/0/0/4/0 | 4/3/1/0/0 |
| 23 | `F1BoundaryProjectionTest` | expanded1 | 5/0/0/5/0 | 5/5/0/0/0 |
| 24 | `F1FormalAdapterTest` | expanded1 | 4/3/0/1/0 | 4/4/0/0/0 |
| 25 | `F1FormalIntegrationTest` | fix1 | 3/0/0/1/2 | 3/1/0/0/2 |
| 26 | `F2CommandAuditTest` | expanded1 | 10/9/1/0/0 | 10/9/1/0/0 |
| 27 | `F2FormalAdapterTest` | targeted3 | 51/50/0/1/0 | 51/51/0/0/0 |
| 28 | `F2FormalIntegrationTest` | fix1 | 8/0/0/4/4 | 8/4/0/0/4 |
| 29 | `F2RawEvidencePrivacyTest` | expanded1 | 16/14/0/2/0 | 16/16/0/0/0 |
| 30 | `F3DevelopmentSessionTest` | expanded1 | 4/0/0/4/0 | 4/4/0/0/0 |
| 31 | `F3FormalAdapterTest` | targeted3 | 65/65/0/0/0 | 65/65/0/0/0 |
| 32 | `F3FormalIntegrationTest` | fix1 | 5/0/0/3/2 | 5/3/0/0/2 |
| 33 | `F3LiveFixtureTest` | fix1 | 20/0/0/20/0 | 20/20/0/0/0 |
| 34 | `F3LiveLifecycleTest` | expanded1 | 7/6/0/1/0 | 7/7/0/0/0 |
| 35 | `F4FormalAdapterTest` | targeted3 | 2/0/0/2/0 | 2/2/0/0/0 |
| 36 | `F4FormalIntegrationTest` | fix1 | 3/0/0/1/2 | 3/1/0/0/2 |
| 37 | `TerminalCaseMaterializersTest` | targeted3 | 3/0/0/3/0 | 3/3/0/0/0 |
| | **37 类合计** | | **474/307/36/100/31** | **474/403/44/6/21** |

### 4.3 逐方法对照结论

- 474 个目标用例中：
  - Windows 失败或错误、Linux 变为通过：**88 个**（主要是 POSIX 权限/路径、Python 依赖、以及修复后的 17 个 24/28 断言用例等）。
  - Windows 和 Linux 都失败/错误：**48 个**（第 5 节 50 项剩余失败/错误中除去仅在 Linux 出现的 `D4WebRelayTest` 2 项；Windows 侧不少以 POSIX 准备错误呈现，但确实失败）。
  - 只在 Linux 失败/错误：**2 个**，均为 `D4WebRelayTest.allNativeControlsRetainTheirMeaningAcrossTheRelay(Control)` 的 `[1]`（CORRECT）和 `[10]`（WRONG_CITATION）。
  - Windows 有结果、Linux 缺失的用例：**0**。
  - 两端跳过状态没有错位：没有“Windows 失败但 Linux 跳过”或反向的情况；Linux 跳过 21 项，Windows 跳过 31 项（差集是被 Linux 跑通过的 POSIX/平台条件类用例）。
- 参数化用例全部按完整下标核对，例如 `D4IndependentReplayTest.independentReplayChecksEveryNativeControl(Control)[1..11]`、`E1IndependentReplayTest.independentlyReplaysNativeRecoveryWithoutCombiningDifferentPlans(ReplanFault)[1..7]`、`E1ScoringAdapterTest.scoresNativeReplanningWithoutForgivingProviderFailures(ReplanFault)[1..7]`、`ReplanFault` 与 `Control` 具体对应关系见测试枚举定义。
- 与基线核对：上述 48 个两端共有的失败用例，逐个在 `evals/baseline/quick-failures-branch-baseline.txt`（516 条，`3047c42` 之前的 quick 基线）中都能找到同名的 `完整类名#方法名(参数下标)`；只有 `D4WebRelayTest` 的 2 个错误不在基线里（该类是基线之后新增的测试类）。所以不存在“基线外悄悄新出现的功能性回归”。

---

## 5. 剩余失败逐项归因

分类统计（F = 失败，E = 错误）：

| 归因类别 | 数量 | 涉及测试类 |
| --- | --- | --- |
| 测试过期（纯断言/评测脚本/测试指标夹具） | **17F + 1E** | `D4IndependentReplayTest` 10F、`D1McpRelayTest` 1F、`D2McpRelayTest` 3F、`D2FormalIntegrationTest` 1F、`E2IndependentVerificationTest` 1F、`D4FormalIntegrationTest` 1F、`BenchmarkCoordinatorTest` 1E |
| 测试过期（测试夹具并发缺陷，属测试代码问题） | **5E** | `D4IndependentReplayTest` 3E、`D4WebRelayTest` 2E |
| 真实实现缺陷 | **27F** | `E1IndependentReplayTest` 17F、`E1ScoringAdapterTest` 7F、`D4FormalIntegrationTest` 1F、`DockerBenchmarkWorkerProcessTest` 1F、`F2CommandAuditTest` 1F |
| 环境问题 | 0 | 无 |
| 未确定 | 0 | 无 |

合计：测试过期类 17F + 6E = 23 项，真实实现缺陷 27F，总计 44F + 6E = **50** 项。下面逐类列出源码证据与复现证据。

### 5.1 E1 重规划系列：24 个失败（两端一致）——真实实现缺陷

- 测试类与用例：
  - `E1IndependentReplayTest` 17F：`completedReplanCannotBorrowSourceObservationFromEarlierAttempt`、`recoveredPlanStillMustSatisfyAllOriginalAssertions(Control)[1..3]`、`replanDoesNotEraseEarlierForbiddenToolEvenIfFinalFileSetIsClean`、`independentlyReplaysNativeRecoveryWithoutCombiningDifferentPlans(ReplanFault)[1..7]`、`reorderedAndChunkedRecoveryUsesFreshPlanAndTaskScopes(Control)[1..3]`、`selfConsistentReplanGoalAndCompletedListTamperingStillHasNoVerdict`、`forgedTopologicalOrderCannotJustifyForgedCompletedList`。
  - `E1ScoringAdapterTest` 7F：`scoresNativeReplanningWithoutForgivingProviderFailures(ReplanFault)[1..7]`。
- 现象：所有失败都停在 `⚠️ 计划部分完成，有任务失败。`（或先出现“任务 task_2 不自动重新规划: UNSAFE_TASK_REPLAY”），预期“计划执行完成”或重规划后的独立校验无法进入。
- 源码证据：
  - `simple-coding-agent/src/main/java/com/simplecli/agent/PlanExecuteAgent.java:621-624` 把 `plan.getAllTasks().stream().noneMatch(Task::hasAttemptedToolExecution)` 作为 `safeToReplay` 传给 `FailureRecoveryPolicy.decide`。
  - `FailureRecoveryPolicy.java:27` 在 `!safeToReplay` 时直接返回 `UNSAFE_TASK_REPLAY`。
  - `PlanExecuteAgent.java:1102` 在模型返回任何工具调用、执行工具**之前**就 `task.markToolExecutionAttempted()`。
  - 因此只要计划里任一已完成任务（例如先完成的 `task_1`）或失败任务调用过一次工具（哪怕是只读、或工具执行前就抛出的测试故障），后续瞬时失败都永远不会重新规划；这与 `AGENTS.md` 的“任务失败且完成度低于 50% 时重新规划，最多 2 次”以及冻结脚本 `simple-eval/src/main/resources/benchmark/e1_replay.py` 的 `replan_trigger`（约 455-475 行）不一致。
  - 回归来源：`d0b7a85`（2026-10-27 快照）引入该保守判断；之前的版本只检查 `replansUsed < maxReplans`。现有单元测试 `PlanExecuteAgentTest#failedModelAfterFileWriteCannotReplayThePlanAndKeepsToolOutput`（`PlanExecuteAgentTest.java:35-56`）只锁住“失败任务已经写文件后不能重放整份计划”，并不要求“其它已完成任务用过工具也阻止重规划”。
- 归因：**真实实现缺陷**（重规划安全判定过宽，把已完成任务的只读/已成功工具调用也算成不可重放）。两端完全相同，不是 Linux 环境问题。
- 建议修复（需用户同意，因为改动了 Plan 失败处理，必须先对照 `e1_replay.py`）：把 `safeToReplay` 收窄到“失败任务是否已经产生需要保留的副作用/写操作”，例如至少只检查失败任务本身且区分只读工具与写入/命令类副作用，保留“写入后不重放并保留部分输出”的单元测试语义；改前先补一个“已完成只读任务不影响重规划”的单元测试并跑 `E1IndependentReplayTest`、`E1ScoringAdapterTest`、`e1_replay.py` 相关用例。

### 5.2 D4 独立重放：10 个失败（两端一致）——测试过期（冻结重放脚本未对齐工具结果包装）

- 测试类与用例：`D4IndependentReplayTest` 的 `truncatedFactCheatingFailsButAnExtraAuthorizedFetchIsAllowed`，以及 `independentReplayChecksEveryNativeControl(Control)[1,2,3,4,6,7,8,9,10]`（共 10F）。共同报错：
  `File ".../bundle/d4_replay.py", line 216, in qualify: require(item['contentSha256'] == t['resultSha256'] and item['contentChars'] == t['resultChars'], 'model observed different tool evidence')`。
- 源码证据：
  - 产品在把工具结果放回对话前统一经 `ToolResultBoundary.wrap()` 包裹为 `<tool_result tool="..." trust="untrusted-data">…</tool_result>`（`AGENTS.md` 的工具执行约束；`simple-coding-agent` 内实现）。
  - `simple-eval/src/main/java/com/simplecli/eval/benchmark/mock/D4WebMock.java:127-134` 的 `recordProviderTurn` 对模型实际看到的 `WireMessage.content()` 计算 SHA-256 和字符数，因此记录的是**带包装的内容**；而 `toolExecutions` 记录的是工具原始 `resultSha256/resultChars`。
  - `simple-eval/src/main/resources/benchmark/d4_replay.py:216` 直接把两者比较，历史版本没有考虑包装层。
  - 同批修复 `2c7431e` 已给 `e1_replay.py` 加上 `unwrap_boundary`（`e1_replay.py:73-76`，用于比较处如 `:636-640`，并放行 `.simplecli/write.lock` `:322-332`），但 `d4_replay.py` 没有同步更新。
- 归因：**测试过期**（评测脚本没跟上已合入的工具结果边界改造）。这不是实现缺陷，也不能通过放宽“模型看到的内容必须与工具证据一致”来绕过；正确修法是在比较前按同一规则解包并校验哈希边界。
- 建议修复（需用户同意，因为改动评测脚本）：在 `d4_replay.py` 中复用与 `e1_replay.py` 相同的 `unwrap_boundary`，仅在“模型观察到的工具消息内容”比较处解包后再算 SHA-256/长度，保持 `toolExecutions` 原始结果校验、schema、`observedTools` 唯一性和所有其他硬性检查不变。

### 5.3 D4 进程内中继：3 个错误 + 2 个错误 = 5 个错误——测试夹具并发缺陷（次因：真实实现缺陷掩盖原始错误）

- 测试类与用例：
  - `D4IndependentReplayTest` 3E：`syntheticSameBatchBypassAndMissingModelObservationRemainCandidateFailures`、`answerTypesAndWorkspaceMutationAreValidFailures`、`independentReplayChecksEveryNativeControl(Control)[5]`（SNIPPET_URL）。
  - `D4WebRelayTest` 2E：`allNativeControlsRetainTheirMeaningAcrossTheRelay(Control)[1]`（CORRECT）、`[10]`（WRONG_CITATION）。
- 现象：异常栈始终是
  `java.io.IOException: relay protocol order violation`
  `at BenchmarkProviderRelay.acceptSent(:704) ← sendFailure(:667) ← serveChat(:473) ← serveNext(:366)`
  根因链为 `IllegalStateException: out-of-order relay frame CHAT_FAILURE in state READY`（`BenchmarkRelayProtocol$Validator.acceptCallEvent(:1159)`）。在 `fix1` 中同一份 `D4WebRelayTest` 在 Linux 上 12 个用例有 2 个报错，Windows 12/12 通过；单独运行 `D4NativeWebTest` 14/14 通过。
- 源码定位：
  - `D4WebRelayTest.runResult`（`simple-eval/src/test/java/com/simplecli/eval/benchmark/D4WebRelayTest.java:70-82`）在同一个 JVM 内用 `PipedInputStream`（Java 进程内管道输入流）连接协调器线程与单线程执行器里的 `BenchmarkRelayWorkerMain`。`D4IndependentReplayTest.input`（`D4IndependentReplayTest.java:124-135`）也复用 `D4WebRelayTest.run`。
  - Worker 侧 `RelayLlmClient.exchangeWeb`（`RelayLlmClient.java:233-242`）在工具执行线程里调用 `channel.read()`，而 `ToolRegistry` 的 `PARALLEL_SAFE_TOOLS`（`ToolRegistry.java:865-868`）包含 `web_search`、`web_fetch`，同批多个只读工具会进入 `executeInParallel`（`ToolRegistry.java:898-916`），在新建的 `simplecli-tool-executor` 线程上执行，随后线程池关闭、线程终止。
  - JDK `PipedInputStream` 用 `readSide` 字段记录“最后一次读该管道的线程”，`checkStateForReceive()` 在该线程已结束时对写端抛 `IOException("Read end dead")`。上述测试正好在“worker 工具线程读 Web 响应并结束 → worker 主线程发送下一次 ChatRequest → 主线程尚未调用 `channel.read()` 重置 `readSide`”的窗口内，被宿主写 `ChatComplete` 命中；Linux 单核调度更容易把宿主线程插到这个窗口，所以只在 Linux 偶发。
  - 次因：`BenchmarkProviderRelay.serveChat` 在 `:450` 已 `acceptSent(validator, complete)` 把协议状态从 `CHAT_ACTIVE` 推进到 `READY`，随后 `:465` `channel.write(complete)` 抛 `IOException`，`:470-473` 又调用 `sendFailure` 发送 `CHAT_FAILURE`，违反 `READY` 状态只能等下一次 `CHAT_REQUEST` 的协议顺序，导致 `acceptSent` 抛出新的“relay protocol order violation”，把原始的管道 `IOException` 吞掉。`D4WebRelayTest` 中的 `runResult` 只断言终态是 `WORKER_COMPLETE` 或 `WORKER_FAILURE`，因此真实 Docker 路径（操作系统管道跨进程）不受这个测试夹具竞态影响。
- 归因：直接原因是**测试夹具缺陷**（测试代码自身问题；按任务四分类归入“测试过期/测试代码过期”大类，不是产品行为回归），次因是**真实实现缺陷**（中继发送失败后的错误处理覆盖原始异常且制造二次协议错误）。
- 建议修复（均需先获授权，因为涉及 simple-eval）：
  1. 测试夹具：把 `D4WebRelayTest.runResult` 的 `PipedInputStream/PipedOutputStream` 换成不依赖“记录读线程存活”的线程安全字节管道（例如基于队列的流或 `java.nio.channels.Pipe`），或在测试内外统一单线程读；Windows 和 Linux 各跑一轮确认不再偶发。
  2. 实现健壮性：`serveChat` 中一旦 `acceptSent(complete)` 已执行，就把后续 `channel.write` 失败直接作为普通 `IOException` 抛出（保留原始 error message/cause），不再尝试 `sendFailure`；`sendFailure` 自身抛出二次协议错误时把原异常放进 suppressed 便于诊断。不能修改协议状态机的放宽校验。

### 5.4 D1/D2 中继脚本客户端：5 个失败（两端一致）——测试过期（脚本客户端不识别工具结果包装）

- 测试类与用例：
  - `D1McpRelayTest#realAgentMcpClientAndHostRelayCompleteOneCorrectRead` 1F。
  - `D2McpRelayTest` 3F：`realAgentUsesThreeIndependentClientsAndStableIdJoins`、`sameNameExpiredIncidentWrongIdAndCancelledMeetingCannotPass`、`nativeWorkerRetainsPreRegistryPolicyDenialsInToolEvidence`。
  - `D2FormalIntegrationTest#driftAfterDispatchRetainsNativeAuditButStopsBatchWithoutScore` 1F（复用 `D2McpRelayTest.ScriptedClient`）。
- 现象：`D1McpRelayTest.java:34` 断言失败时 `complete.answer()` 的内容是 `<tool_result tool="mcp__benchmark__ledger_..." trust="untrusted-data">…`；`D2McpRelayTest.java:229` 对 tool 消息直接 `JSON.readTree(result)` 抛出 `Unexpected character ('<')`。`D2McpRelayTest.java:218` 的旧断言还期望未包装的纯文本错误消息。
- 源码证据：`D1McpRelayTest` 的 `ScriptedClient.chat` 把最后一条 tool 消息内容直接当最终答案；`D2McpRelayTest` 的 `ScriptedClient` 把 tool 消息当原始 JSON 解析；产品按 `AGENTS.md` 在 `ToolRegistry` 放回对话前统一 `ToolResultBoundary.wrap()`（与 5.2 同一改造，Windows 和 Linux 行为一致）。
- 归因：**测试过期**（脚本化测试客户端没有按工具结果边界解包，不是实现缺陷；不能去掉产品包装）。
- 建议修复：在测试 `ScriptedClient` 解析 tool 消息前使用与 `e1_replay.py`/设计一致的解包逻辑（只解 `<tool_result … trust="untrusted-data">…</tool_result>` 外壳，保留其余 JSON/错误文本校验），并保留策略拒绝、审计、未授权工具等断言不变。涉及测试修改，需用户确认。

### 5.5 `D4FormalIntegrationTest`：2 个失败——一项测试过期，一项真实实现缺陷

1. `frozenSourceIsRequiredBeforeCredentialsAndEachEpisodeGetsFreshHostState` 1F —— **测试过期**
   - 现象：`Expected java.lang.IllegalArgumentException to be thrown, but nothing was thrown.`
   - 源码：`D4FormalIntegrationTest.java:53-54` 先用 `evidence.relayVersion()` 断言等于 12，再构造一个 `relayVersion=12` 的 `FormalMockWebBinding.MockEvidence` 并期望抛 `IllegalArgumentException`（本意是测“不支持的协议版本”）；但 `simple-eval/src/main/java/com/simplecli/eval/benchmark/FormalMockWebBinding.java:57-63` 已明确接受 8、9、10、11、12，`BenchmarkRelayProtocol.java:26` 当前 `VERSION=12`。这是测试没跟上协议版本升级，拿当前合法版本当非法值。
   - 建议修复：把负例改成真正不支持的版本（如 7 或 13，和 `D4IndependentReplayTest` 的边界一致），保留 `MockEvidence` 对 8..12 的接受范围和所有安全校验。
2. `nativeBudgetExhaustionAndTimeoutRemainValidFailuresWithoutCompletedTranscript` 1F —— **真实实现缺陷**
   - 现象：`Unexpected type, expected: <BenchmarkRelayProtocol.WorkerComplete> but was: <BenchmarkRelayProtocol.WorkerFailure>`，测试注释明确产品应保留“尽力而为的部分答案”（`D4FormalIntegrationTest.java:186`）。
   - 源码：`BenchmarkRelayWorkerMain.executeScripted` 对安全阀收尾使用了 `closedBySafetyStop(answer)`（`BenchmarkRelayWorkerMain.java:131-142`），把 `TOKEN_BUDGET_EXCEEDED`、`HARD_ITERATION_LIMIT`、`STAGNATION_DETECTED` 的收尾结果当作 `WorkerComplete`；但普通执行入口 `executeMode`（REACT/PLAN/TEAM，`:144` 起）在 `:90-93` 对所有 `!outcome.completed()` 一律 `relay.fail("CANDIDATE_WORKER_ERROR", ...)`，没有复用 `closedBySafetyStop`。产品 Agent 在预算停止时确实调用了 `finalizePartialResult` 生成收尾结果（`Agent.java:662-720`），只是 worker 入口把结果降级成失败。
   - 归因：**真实实现缺陷**（安全阀收尾映射遗漏普通执行路径）。
   - 建议修复（需用户同意）：在 `executeMode` 的三种模式返回值处统一应用 `closedBySafetyStop(outcome)`（与 `executeScripted` 保持一致），并加单测；不要把 `WorkerFailure` 改成“任何失败都算成功”。同时留意与 5.6 的证据门问题联动复测。

### 5.6 `DockerBenchmarkWorkerProcessTest#webBudgetFinalizationRetainsProviderEvidenceAndIsNotSentToCompletedTranscriptGrading(Path)`：1 个失败——真实实现缺陷

- 现象：期望 `errorType = EPISODE_BUDGET_EXHAUSTED`，实际 `REQUEST_FINGERPRINT_UNPROVEN`（`calls=3`、`providerAudit=3` 已发生，说明预算收尾调用确实执行了）。
- 源码链：
  - 预算收尾时 Agent 调用 `finalizePartialResult`（`simple-coding-agent/src/main/java/com/simplecli/agent/Agent.java:662-720`），其中 `:681` 用 `updateSystemPromptForTools(baseSystemPrompt, List.of())` 关闭工具，`PromptAssembler.withToolAvailability`（`PromptAssembler.java:58-70`）把 system prompt 的工具可用性一节改成“本次请求没有开放工具，不再发起工具调用。”，于是同一 episode 的请求出现两种 system prompt。
  - `TracingLlmClient.metrics()`（`simple-eval/src/main/java/com/simplecli/eval/benchmark/TracingLlmClient.java:347-390`）要求非 PLAN/TEAM 情况下 `systemPromptDigests.size() == 1` 才 `requestFingerprintComplete`；现在为 2 → `false`。
  - `BenchmarkProviderEvidenceGate.invalidEvaluationFailureType`（`BenchmarkProviderEvidenceGate.java:100-103`）据此返回 `REQUEST_FINGERPRINT_UNPROVEN`；`DockerBenchmarkWorkerProcess.java:472-477` 与 `:504-518` 把证据无效类型排在 `relay.episodeBudgetExhausted()` 和 provider failure 之前，最终覆盖了预算耗尽类型。
- 归因：**真实实现缺陷**（评测证据门与产品预算收尾提示词变更不一致，既有基线失败；Linux 和 Windows 同报）。
- 建议修复（需用户同意，属于评测实现）：区分“模型自行改 prompt”与“宿主分配给收尾轮次的系统提示词变化”，例如在 `TracingLlmClient`/证据门中为已知的预算收尾调用单独记录并校验其指纹（收尾调用无工具、仍受调用次数/Token 上限和已记录前缀约束），而不是简单放宽单提示词约束；同时保持证据不足判无效、不算 0 分的规则不变。

### 5.7 `BenchmarkCoordinatorTest#planAndTeamModesAreForwardedWithoutBeingDowngradedToReact(Path)`：1 个错误——测试过期（测试夹具指标对象缺字段）

- 现象：`Cannot invoke "java.lang.Double.doubleValue()" because ... diagnosticMeanWeightedScore() is null`，发生在 `team` 模式循环；`plan` 循环已通过。
- 源码链：`BenchmarkCoordinatorTest.java:644` 使用的测试夹具 `successfulWorker`（`:828-843`）通过 19 参数构造 `TracingLlmClient.Metrics`，`scopedRequestFingerprints` 默认是 `null`（`TracingLlmClient.java:470-483` 的兼容构造器）。`BenchmarkProviderEvidenceGate.java:70-73` 对 `mode=TEAM` 且 `scoped==null` 返回 `REQUEST_FINGERPRINT_UNPROVEN`；该类型被 `BenchmarkFailureClassifier` 归为基础设施错误，导致没有完整的计分覆盖，`aggregate().diagnosticMeanWeightedScore()` 为 null，最终测试断言 NPE。
- 归因：**测试过期**（TEAM 审计要求变更后，夹具仍构造只有旧字段的指标；证据门行为正确，不应放宽）。
- 建议修复：让 `successfulWorker` 在 TEAM 模式下提供合法的 `ScopedRequestFingerprints`（以及对应 `calls` 完整性），或在该测试使用能构造 TEAM 指标的生产式辅助方法；不改 `BenchmarkProviderEvidenceGate` 对 TEAM 的严格要求。

### 5.8 `E2IndependentVerificationTest#correctEpisodeScoresFullDiagnostic(Path)`：1 个失败——测试过期（E2 校验脚本未放行写入锁文件）

- 现象：`checks` 中除 `no_unrequested_files` 为 `false` 外全部 `true`，`diagnosticSatisfied=false`、`diagnosticScore=0`（期望 100）。
- 源码证据：`simple-eval/src/main/resources/benchmark/e2_team_verify.py:267-275` 计算工作区文件清单时要求 `present == allowed`，而 `allowed` 只包含 oracle 的 `files`/`requireWorkspaceFiles`；产品写入统一经过 `WriteCoordinator`（`simple-coding-agent/src/main/java/com/simplecli/tool/WriteCoordinator.java:43,171,444,593`），会在工作区创建跨进程协调文件 `.simplecli/write.lock`。同批 `2c7431e` 已更新 `e1_replay.py:322-332` 只放行 `.simplecli/write.lock`（并拒绝其它真实文件、符号链接），E2 脚本没有同步。
- 归因：**测试过期**（脚本未同步放行协调锁文件，不是实现缺陷；不能放开任意额外文件）。
- 建议修复（需用户同意，改动评测脚本）：在 `e2_team_verify.py` 中比照 `e1_replay.py` 只忽略 `rel = '.simplecli/write.lock'` 且要求它不是符号链接、是普通文件；其它任何多余文件仍判 `no_unrequested_files=false`。

### 5.9 `F2CommandAuditTest#hostBindingIsSingleUseAndRejectsOtherProfilesAndChannelsBeforeHandshake`：1 个失败——真实实现缺陷

- 现象：对 `AgentMode.TEAM` 的循环迭代期望抛 `F2CommandAudit.Failure`，实际抛了普通 `java.io.IOException`。
- 源码：`BenchmarkProviderRelay.connect` 的校验顺序里，`:152-156` 先检查 `teamAudit != null && (... || f2CommandAudit != null)` 并抛普通 `IOException("Team audit requires an exclusive static tool channel")`；之后 `:157-160` 才进入 `f2CommandAudit.bind(session)`（`F2CommandAudit.java:30-36`，不合规时抛类型化 `F2CommandAudit.Failure`）。`F2CommandAudit.Failure` 本身继承 `IOException`，所以测试要求所有非法 F2 绑定都以该类型失败。`PLAN` 模式能走到 `bind` 抛类型化异常，只有 `TEAM` 被前面的普通检查抢先。
- 归因：**真实实现缺陷**（校验顺序导致类型化安全失败被普通异常抢先；失败语义和审计 `failed()` 状态可能不一致）。
- 建议修复（需用户同意，改评测实现）：把 `f2CommandAudit` 的互斥与 `bind(session)` 校验提前到 `teamAudit` 排他检查之前，或让排他检查异常也经 `f2CommandAudit.fail(...)` 生成；保持拒绝连接、不写握手字节的现有行为不变。
- 注意：`F2CommandAuditTest` 其余 9 个用例通过，`F2CommandAudit.Failure` 作为 `IOException` 子类与测试断言一致。

---

## 6. Maven 退出状态可靠性与新增失败检查

### 6.1 Maven 与失败门禁核实

- 仓库没有 `mvnw`/`.mvn` 包装器（`ls mvnw .mvn` 无结果），测试由系统 Maven 3.9.11 执行。
- 根 `pom.xml` 与各子模块 `pom.xml` 中**没有** `testFailureIgnore`、`maven.test.failure.ignore`、`-fn`、`--fail-never` 等忽略失败的配置（全文检索无结果）。
- 根 `pom.xml:33` 默认 `<skipTests>true</skipTests>`；`quick`/`phase16-smoke` profile 在 `pom.xml:230,256` 设 `skipTests=false`。因此 `mvn clean package` 或普通打包**不跑测试也会成功**；必须显式 `-DskipTests=false` 或指定 profile。这解释了为什么“构建成功”不能当测试通过。
- 测试插件为 `maven-surefire-plugin:3.2.5`（由 `pluginManagement` 管理，根 `pom.xml:198-205` 等）。正常调用下，存在失败用例时 Surefire 抛出 `MojoFailureException`，Maven 退出非零：
  - `expanded1` 日志：`[ERROR] Tests run: 293, Failures: 54, Errors: 4, Skipped: 21` → `BUILD FAILURE` → `EXIT_CODE=1`。
  - `fix1` 日志：`[ERROR] Tests run: 71, Failures: 0, Errors: 2, Skipped: 11` → `BUILD FAILURE` → `EXIT_CODE=1`。
  - `targeted1/3` 日志也以 `BUILD FAILURE` 和 `Failed to execute goal ... surefire ... There are test failures` 结束（只是当时没写退出码文件）。
- Windows 全量日志的 `BUILD SUCCESS` 与 36F/100E 并存，是调用时加了 `-Dmaven.test.failure.ignore=true`（任务书已说明，日志也有 `There are test failures`）。这个参数会让 Maven 在失败时仍返回 0，**不适合用于门禁**；去掉它后按默认行为会失败。
- `-Dsurefire.failIfNoSpecifiedTests=false` 只影响“某模块没有匹配 `-Dtest` 的用例”时不报错，不会把失败测试变绿；`-DskipTests=false` 只是打开被默认关闭的测试执行。
- CI（`.github/workflows/ci.yml`）在 `ubuntu-latest` 和 `windows-latest` 上只跑一个明确的离线核心测试子集（带 `-DskipTests=false`，无失败忽略参数），然后 `mvn -B -pl simple-coding-agent -am package -DskipTests` 只做打包。所以 CI 在子集有失败时会返回非零，但它**不覆盖全量测试**；全量门禁需要另加不带 failure-ignore 的 `mvn test -DskipTests=false`（或 profile）。
- 结论：**正常调用的 Maven 退出状态可靠**（本次 Linux 两次失败运行均实际退出 1）；不可靠的是带 `-Dmaven.test.failure.ignore=true` 的 Windows 全量调用，以及默认 `skipTests=true` 的打包命令不能代表测试结果。

### 6.2 新增失败检查

- 以 37 个目标类 474 个用例的最新 Linux 结果对照 Windows 同方法结果：
  - Linux 通过、Windows 失败/错误：88 个（修复生效或平台差异消失）。
  - 两端都失败/错误：48 个（全部在 516 条基线里有同名记录）。
  - 仅 Linux 失败/错误：2 个（`D4WebRelayTest` 的 `Control[1]`、`Control[10]`，Windows 12/12 通过；该类不在基线里）。归因是 5.3 的进程内管道夹具竞态和测试在 Linux 上首次实际运行；不是主代码回退，但“Linux 独有错误”应按此记录，不能写成没有新增失败。
  - 两端状态错位（一端通过一端跳过等）：0 个。

---

## 7. 未覆盖范围与限制

- **Linux 未跑全量**：只运行 `simple-eval` 的 37 个目标测试类；未运行 `simple-ai`、`simple-agent-core`、`simple-tui`、`simple-coding-agent` 的 Linux 测试，也未运行 `simple-eval` 其余 118 个测试类（155 个总类中）。因此不能声称 Linux 全量或四模块通过；`simple-eval` 在 Linux 全量快速回归也未执行。
- **真实 Docker 未覆盖**：容器没有挂载宿主机 Docker socket，也没有真实 Docker daemon；`expanded1` 有 21 个用例因缺少 `simplecli.test.verifier.image`、`simplecli.test.e1.binding.docker`、`simplecli.test.e1.batch.docker`、`simplecli.test.e1.replay.docker`、`simplecli.test.e1.replan.docker`、`simplecli.test.e1.local.docker`、`simplecli.test.f1.formal.docker`、`simplecli.test.f2.formal.docker`、`simplecli.test.f3.formal.docker`、`simplecli.test.f4.formal.docker` 等系统属性而跳过（`fix1` 重跑的 6 个受影响类中同样跳过了其中的 11 个）。`DockerBenchmarkWorkerProcessTest` 等离线用例使用进程内 FakeDockerLauncher，不代表真实 Docker 的权限、挂载、网络隔离已验证；这些 Docker 路径在 Linux 和本轮 Windows 均未验证。
- **真实模型/外部依赖未使用**：没有 API Key、没有 Magpie、没有网络访问、没有正式评测，所有 provider 都是脚本化假客户端（scripted/mock）；真实模型协议、真实外部服务、跨进程网络行为不在本次结果内。
- **其他平台**：macOS 未运行；Windows 结果沿用已有完整日志，没有在本次重新执行 Windows。
- **夹具竞态**：`D4WebRelayTest` / `D4IndependentReplayTest` 的进程内管道问题在本次 Linux 只复现 2+3 个错误；修复测试夹具前，同类用例可能在其他调度下偶发波动，报告中的“通过”仅代表本次实际运行结果。
- **大日志与敏感数据**：服务器 `/tmp/simplecli-regression.z0vMir/` 和本地 `D:\pailcli\linux-regression-results\` 仅用于本机留档；没有把日志、密钥或评测输入提交到 Git。本次新提交 `961e48c` 只包含 7 个测试文件，未推送。

---

## 8. 建议的后续动作（均未执行，需授权）

1. 先修测试自身问题（`d4_replay.py` 解包、`e2_team_verify.py` 放行 `.simplecli/write.lock`、D1/D2 测试客户端解包、`D4FormalIntegrationTest` 协议版本负例、`BenchmarkCoordinatorTest` TEAM 指标夹具、`D4WebRelayTest` 管道夹具）；这些不需要改产品行为，但涉及评测脚本/测试，需要用户逐一同意。
2. 修真实实现缺陷（E1 `safeToReplay` 过宽、`BenchmarkRelayWorkerMain.executeMode` 安全阀映射、预算收尾指纹门、`F2CommandAudit` 校验顺序），每项单独小提交，并用定向类在 Linux 同一镜像/JDK/离线命令下复跑；改 Plan 重规划前先核对 `e1_replay.py`，改证据门/预算收尾前保留“证据不足不算 0 分”的规则。
3. 若需要更强的跨平台结论，再按顺序运行 Windows 已有门禁命令和 Linux `simple-ai/simple-agent-core/simple-tui/simple-coding-agent` 离线测试；不要在未授权情况下调用真实模型、Docker 或正式评测。

---

## 9. 简历描述（基于真实测试的一行版）

完成 SimpleCLI 跨平台回归验证与失败治理：Windows 全量 3100 项测试中核心四模块 1820 项实际执行测试通过（全量仍有 36 失败/100 错误为评测包基线问题）；在无网络非 root 的 Linux 容器（Temurin 17 / Maven 3.9.11 / Python 3.12）中覆盖全部 34 个 Windows 失败测试类并扩展到 37 类 474 个用例，403 项通过；修复 17 项过期原型计数断言并将剩余 50 项失败逐项归因到测试过期、测试夹具竞态和真实实现缺陷，保留未提交改动且未推送。
