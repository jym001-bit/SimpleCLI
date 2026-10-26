# SimpleCLI 教程与面试题

这里是 SimpleCLI 配套文章的唯一源。javabetter.cn 上 `/sidebar/itwanger/simplecli/` 下的页面是副本，改动先在这里完成，再用 `tools/sync-articles-to-javabetter.sh` 同步过去，线上 URL 保持不变。

文章 frontmatter 沿用 VuePress 格式（title / shortTitle / description / tag / category / author / date），图片统一走 CDN 链接，两边可以直接复用同一份 Markdown。改文章时以当前源码为准，涉及的源码事实优先引用 `AGENTS.md` 和对应类。

## 从零实现系列

| 文章 | 主题 |
|---|---|
| [build-agent-from-scratch.md](build-agent-from-scratch.md) | 第 1 期：ReAct 循环与工具注册 |
| [build-agent-p2-plan-execute.md](build-agent-p2-plan-execute.md) | 第 2 期：Plan-and-Execute 与 DAG 调度 |
| [build-agent-p3-memory.md](build-agent-p3-memory.md) | 第 3 期：短期记忆、长期记忆与上下文压缩 |
| [build-agent-p4-rag.md](build-agent-p4-rag.md) | 第 4 期：RAG 代码检索 |
| [simplecli-multi-agent.md](simplecli-multi-agent.md) | 第 5 期：Multi-Agent 协作 |
| [simplecli-hitl.md](simplecli-hitl.md) | 第 6 期：HITL 人工审批 |
| [simplecli-async-parallel.md](simplecli-async-parallel.md) | 第 7 期：异步与并行工具调用 |
| [simplecli-multi-model.md](simplecli-multi-model.md) | 第 8 期：多模型切换 |
| [simplecli-websearch-webfetch.md](simplecli-websearch-webfetch.md) | 第 9 期：联网能力 |
| [simplecli-mcp.md](simplecli-mcp.md) | 第 10 期：MCP 协议核心 |
| [simplecli-mcp-advanced.md](simplecli-mcp-advanced.md) | 第 11 期：MCP 高级能力 |
| [simplecli-chrome-devtools-mcp.md](simplecli-chrome-devtools-mcp.md) | 第 13 期：Chrome DevTools MCP |
| [simplecli-cdp-session-reuse.md](simplecli-cdp-session-reuse.md) | 第 14 期：CDP 会话复用 |
| [simplecli-skill-system.md](simplecli-skill-system.md) | 第 15 期：Skill 系统 |
| [simplecli-image-input.md](simplecli-image-input.md) | 第 21 期：图片输入 |
| [simplecli-agentbench.md](simplecli-agentbench.md) | 自建评测集：28 道题、证据检查与 LLM-as-a-Judge |

## 面试题

| 文章 | 主题 |
|---|---|
| [simplecli-interview-agent-core.md](simplecli-interview-agent-core.md) | Agent 核心架构 |
| [simplecli-interview-memory-context.md](simplecli-interview-memory-context.md) | 记忆与上下文 |
| [simplecli-interview-tool-security.md](simplecli-interview-tool-security.md) | 工具与安全 |
| [simplecli-interview-prompt-skill.md](simplecli-interview-prompt-skill.md) | Prompt 与 Skill |
| [simplecli-interview-multi-model.md](simplecli-interview-multi-model.md) | 多模型与成本 |
| [simplecli-interview-mcp.md](simplecli-interview-mcp.md) | MCP 协议与生态 |
| [simplecli-interview-productization.md](simplecli-interview-productization.md) | 产品化工程 |

## 其他

| 文章 | 主题 |
|---|---|
| [simplecli-xuexiluxian.md](simplecli-xuexiluxian.md) | 学习路线 |
| [simplecli-go-launch.md](simplecli-go-launch.md) | Go 版上线 |
| [simplecli-python-launch.md](simplecli-python-launch.md) | Python 版上线 |
| [simplecli-ts-launch.md](simplecli-ts-launch.md) | TypeScript 版上线 |
