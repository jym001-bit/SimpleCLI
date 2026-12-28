# SimpleCLI 自动化回归

需要 JDK 17、Maven、Python 3.11 以上。在仓库根目录运行以下 Linux 命令。依赖安装和首次构建需要访问软件仓库。测试只使用本地回环 HTTP 和 Java 模拟客户端。

    python3 -m venv target/qa-env
    source target/qa-env/bin/activate
    python -m pip install -r qa/requirements.txt
    mvn -B -pl simple-eval -am package -DskipTests
    python qa/run.py

Windows 可使用虚拟环境的 Scripts/python.exe。默认测试 target/simplecli-eval-1.0-SNAPSHOT.jar，可通过 SIMPLECLI_EVAL_JAR 选择其他构建。

每次在 target/qa/时间戳 下生成 JUnit XML、summary.json 和 Allure 原始结果。安装 Allure CLI 后运行 allure serve 对应目录下的 allure-results。对比运行使用 python qa/run.py --baseline 上次的summary.json路径，changes 中记录旧状态和新状态，缺失一侧为 null。比较只看判定，耗时在各自报告中。测试失败时沿用 Pytest 非零退出码。代码提交前只添加源文件。

## 测试口径

20 项 ReAct 进程级测试覆盖工具反馈、同路径写入、异常、文件边界、预算与超时。4 项独立判分器测试构造乱序、同轮恢复、反馈缺失和文件错误。每题独立临时工作区、用户目录及端口。模型决策由脚本指定，Java 工具和执行循环实际运行。脚本自动批准预设的本地操作，限用仓库内受控用例。

## 预算缺陷复测

    python -m pytest qa -q -k "budget or error_at_limit"

旧版达到请求上限后拒绝下一次调用，通用异常处理把它转成普通执行错误。计数器现在同步检查和占用额度，记录实际拒绝，退出时结合执行状态分类。预算 2 的循环应只发两次请求，退出码 2、budget_exhausted。恰好用完额度时正常结束仍为 0、completed，供应商故障仍为 4、error。
