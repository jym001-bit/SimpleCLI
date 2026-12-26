# Contributing to SimpleCLI / 参与贡献

Issues and pull requests are welcome in English or Chinese.

Please follow the [community conduct policy](CODE_OF_CONDUCT.md).

1. Fork the repository and choose the branch corresponding to the feature. The latest development work is on `layered-refactor`.
2. Install JDK 17 or later and Maven. Read [AGENTS.md](AGENTS.md) and [the architecture reference](docs/agents-reference.md) for module boundaries.
3. Keep each change focused. Explain the problem, how to reproduce it, the expected behavior and the tests you ran.
4. Run the relevant offline tests before opening a pull request:

```sh
mvn -pl simple-coding-agent -am test -DskipTests=false -Dsurefire.failIfNoSpecifiedTests=false -Dtest=ToolRegistryTest,AgentExecutionKernelTest
mvn -pl simple-coding-agent -am package -DskipTests
```

Use temporary projects and fake model clients for automated tests. Never commit API keys, personal configuration, generated build output or private conversation logs. For model-dependent changes, document the provider, model and test conditions.

提交问题时，请附上版本、操作系统、JDK 版本、复现步骤和脱敏日志。提交代码时，请说明修改原因、验证结果以及原有行为是否受影响。欢迎先通过 Issue 讨论较大的功能设计。

By contributing, you agree to license your original contribution under the project [MIT license](LICENSE). Third-party material retains its own license.
