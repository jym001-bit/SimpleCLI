package com.simplecli.cli;

import com.simplecli.mcp.mention.AtMentionCompleter;
import com.simplecli.mcp.resources.McpResourceDescriptor;
import com.simplecli.skill.Skill;
import com.simplecli.config.SimpleCliConfig;
import com.simplecli.config.ModelCatalog;
import org.jline.reader.Candidate;
import org.jline.reader.Completer;
import org.jline.reader.LineReader;
import org.jline.reader.ParsedLine;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

final class SimpleCliCompleter implements Completer {
    private final Supplier<List<McpResourceDescriptor>> resourceSupplier;
    private final Supplier<List<Skill>> skillSupplier;
    private final Supplier<SimpleCliConfig> configSupplier;

    SimpleCliCompleter(Supplier<List<McpResourceDescriptor>> resourceSupplier) {
        this(resourceSupplier, List::of);
    }

    SimpleCliCompleter(Supplier<List<McpResourceDescriptor>> resourceSupplier,
                    Supplier<List<Skill>> skillSupplier) {
        this(resourceSupplier, skillSupplier, () -> null);
    }

    SimpleCliCompleter(Supplier<List<McpResourceDescriptor>> resourceSupplier,
                    Supplier<List<Skill>> skillSupplier, Supplier<SimpleCliConfig> configSupplier) {
        this.configSupplier = configSupplier;
        this.resourceSupplier = resourceSupplier;
        this.skillSupplier = skillSupplier == null ? List::of : skillSupplier;
    }

    @Override
    public void complete(LineReader reader, ParsedLine line, List<Candidate> candidates) {
        if (line == null || candidates == null) {
            return;
        }
        String input = line.line() == null ? "" : line.line();
        String word = line.word() == null ? "" : line.word();
        if (word.startsWith("@image:")) {
            completeImagePath(line, candidates);
            return;
        }
        if (input.startsWith("/")) {
            completeSlashCommand(line, candidates);
            return;
        }
        new AtMentionCompleter(resourceSupplier).complete(reader, line, candidates);
        completeLocalPathMention(line, candidates);
    }

    private void completeSlashCommand(ParsedLine line, List<Candidate> candidates) {
        String input = line.line() == null ? "" : line.line();
        if (completeModel(input, candidates)
                || completeConfig(input, candidates)
                || completeMcp(input, candidates)
                || completeSkill(input, candidates)
                || completeTask(input, candidates)
                || completeBrowser(input, candidates)
                || completeSwitch(input, candidates)
                || completeSnapshot(input, candidates)
                || completeRecovery(input, candidates)) {
            return;
        }

        int cursor = Math.max(0, Math.min(line.cursor(), input.length()));
        String prefix = input.substring(0, cursor);
        String word = line.word() == null ? "" : line.word();
        int replacementStart = Math.max(0, prefix.length() - word.length());

        for (CliStatusDisplay.SlashCommandHint hint : CliStatusDisplay.slashCommandHints()) {
            String command = hint.insertText();
            if (!command.startsWith(prefix)) {
                continue;
            }
            String value = command.substring(Math.min(replacementStart, command.length()));
            candidates.add(new Candidate(
                    value,
                    hint.display(),
                    "SimpleCLI 命令",
                    hint.description(),
                    null,
                    null,
                    true
            ));
        }
    }

    private boolean completeModel(String input, List<Candidate> candidates) {
        if (input.length() > 6 && !input.regionMatches(true, 0, "/model", 0, 6)) {
            return false;
        }
        if (!input.equalsIgnoreCase("/model") && !input.regionMatches(true, 0, "/model ", 0, 7)) {
            return false;
        }
        String value = input.length() <= 7 ? "" : input.substring(7);
        String[] parts = value.split("\\s+", -1);
        if (parts.length == 2 && List.of("list", "refresh", "add").contains(parts[0])) {
            for (String provider : ModelCatalog.BUILTINS.keySet()) {
                addMatching(candidates, "供应商", parts[1], option(provider, "模型供应商"));
            }
            return true;
        }
        SimpleCliConfig config = configSupplier.get();
        if (config != null && parts.length == 1) {
            for (String provider : ModelCatalog.BUILTINS.keySet()) {
                for (String id : ModelCatalog.entries(config, provider).keySet()) {
                    addMatching(candidates, "已登记模型", value, option(provider + "/" + id, "切换并保存"));
                }
            }
        }
        addMatching(candidates, "模型", value,
                option("list", "查看模型列表与能力"),
                option("refresh ", "手动刷新模型列表"),
                option("add ", "添加或更新模型能力"),
                option("deepseek", "查看 DeepSeek 的模型列表"),
                option("glm", "查看 GLM 的模型列表"),
                option("hunyuan", "查看混元的模型列表"),
                option("step", "查看 StepFun 的模型列表"),
                option("kimi", "查看 Kimi 的模型列表"),
                option("opencode-go", "查看 OpenCode Go 的模型列表"),
                option("freellmapi", "查看本地 FreeLLMAPI 的模型列表"),
                option("xfyun", "查看讯飞星辰 MaaS 的模型列表"),
                option("agnes", "查看 Agnes 的模型列表"),
                option("deepseek-flash", "切换到 DeepSeek V4.1 Flash，默认模型，支持图片"),
                option("hy4-preview", "切换到混元 Hy4 preview"),
                option("glm-5.3-flash", "切换到 GLM-5.3-Flash 1M 长上下文"),
                option("glm-5.1", "切换到 GLM-5.1 长上下文"),
                option("glm-5v-turbo", "切换到 GLM-5V 多模态"),
                option("deepseek/deepseek-flash", "切换到 DeepSeek V4.1 Flash，默认模型，支持图片"),
                option("glm/glm-5.3-flash", "切换到 GLM-5.3-Flash"));
        return true;
    }

    private boolean completeConfig(String input, List<Candidate> candidates) {
        if (!input.equalsIgnoreCase("/config") && !input.regionMatches(true, 0, "/config ", 0, 8)) {
            return false;
        }
        String payload = input.length() <= 8 ? "" : input.substring(8);
        String[] parts = payload.trim().isEmpty() ? new String[0] : payload.trim().split("\\s+");
        if (parts.length <= 1 && !payload.endsWith(" ")) {
            addMatching(candidates, "配置", payload,
                    option("provider ", "配置 provider", "/config provider <name>"));
            return true;
        }
        if (parts.length >= 1 && "provider".equalsIgnoreCase(parts[0])) {
            String prefix = payload.endsWith(" ") ? "" : parts[parts.length - 1];
            if (parts.length <= 2 && !payload.contains("--")) {
                addMatching(candidates, "Provider", prefix,
                        option("opencode-go ", "OpenCode Go 套餐"),
                        option("freellmapi ", "本地 FreeLLMAPI"),
                        option("glm ", "GLM"),
                        option("deepseek ", "DeepSeek"),
                        option("hunyuan ", "混元 Hy4"),
                        option("step ", "StepFun"),
                        option("kimi ", "Kimi/Moonshot"),
                        option("xfyun ", "讯飞星辰 MaaS"),
                        option("agnes ", "Agnes 2.0 Flash"));
                return true;
            }
            addMatching(candidates, "配置项", prefix,
                    option("--base-url ", "OpenAI-compatible base URL"),
                    option("--api-key ", "API Key"),
                    option("--model ", "模型名"),
                    option("--lora-id ", "讯飞 MaaS resourceId"),
                    option("--default", "设为默认 provider"));
            return true;
        }
        return true;
    }

    private boolean completeMcp(String input, List<Candidate> candidates) {
        if (!input.equalsIgnoreCase("/mcp") && !input.regionMatches(true, 0, "/mcp ", 0, 5)) {
            return false;
        }
        String payload = input.length() <= 5 ? "" : input.substring(5);
        String[] parts = payload.trim().isEmpty() ? new String[0] : payload.trim().split("\\s+");
        if (parts.length <= 1 && !payload.endsWith(" ")) {
            addMatching(candidates, "MCP 命令", payload,
                    option("restart ", "重启 MCP server", "/mcp restart <name>"),
                    option("logs ", "查看 MCP server stderr", "/mcp logs <name>"),
                    option("disable ", "禁用 MCP server", "/mcp disable <name>"),
                    option("enable ", "启用 MCP server", "/mcp enable <name>"),
                    option("trust ", "确认并启动项目级 MCP server", "/mcp trust <name>"),
                    option("resources ", "查看 MCP resources", "/mcp resources <name>"),
                    option("prompts ", "查看 MCP prompts", "/mcp prompts <name>"));
            return true;
        }
        String sub = parts.length == 0 ? "" : parts[0].toLowerCase();
        if (List.of("restart", "logs", "disable", "enable", "trust", "resources", "prompts").contains(sub)) {
            String prefix = payload.endsWith(" ") ? "" : parts.length >= 2 ? parts[parts.length - 1] : "";
            addServerCandidates(candidates, prefix);
            return true;
        }
        return true;
    }

    private boolean completeSkill(String input, List<Candidate> candidates) {
        if (!input.equalsIgnoreCase("/skill") && !input.regionMatches(true, 0, "/skill ", 0, 7)) {
            return false;
        }
        String payload = input.length() <= 7 ? "" : input.substring(7);
        String[] parts = payload.trim().isEmpty() ? new String[0] : payload.trim().split("\\s+");
        if (parts.length <= 1 && !payload.endsWith(" ")) {
            addMatching(candidates, "Skill 命令", payload,
                    option("list", "查看 skill 列表"),
                    option("show ", "查看 SKILL.md 全文"),
                    option("on ", "启用 skill"),
                    option("off ", "禁用 skill"),
                    option("trust ", "信任项目级 skill"),
                    option("reload", "重新扫描 skill 目录"));
            return true;
        }
        String sub = parts.length == 0 ? "" : parts[0].toLowerCase();
        if (List.of("show", "on", "off", "trust").contains(sub)) {
            String prefix = payload.endsWith(" ") ? "" : parts.length >= 2 ? parts[parts.length - 1] : "";
            addSkillCandidates(candidates, prefix);
            return true;
        }
        return true;
    }

    private boolean completeTask(String input, List<Candidate> candidates) {
        if (!input.equalsIgnoreCase("/task") && !input.regionMatches(true, 0, "/task ", 0, 6)) {
            return false;
        }
        String payload = input.length() <= 6 ? "" : input.substring(6);
        addMatching(candidates, "后台任务", payload,
                option("list", "查看后台任务列表"),
                option("add ", "提交后台任务"),
                option("cancel ", "取消后台任务"),
                option("log ", "查看后台任务结果"));
        return true;
    }

    private boolean completeBrowser(String input, List<Candidate> candidates) {
        if (!input.equalsIgnoreCase("/browser") && !input.regionMatches(true, 0, "/browser ", 0, 9)) {
            return false;
        }
        String payload = input.length() <= 9 ? "" : input.substring(9);
        addMatching(candidates, "浏览器", payload,
                option("status", "查看浏览器会话状态"),
                option("connect", "复用登录态 Chrome"),
                option("tabs", "查看 shared 模式真实 Chrome tab"),
                option("disconnect", "切回 isolated 模式"));
        return true;
    }

    private boolean completeSwitch(String input, List<Candidate> candidates) {
        if (!input.equalsIgnoreCase("/switch") && !input.regionMatches(true, 0, "/switch ", 0, 8)) {
            return false;
        }
        if (input.equalsIgnoreCase("/switch")) {
            candidates.add(new Candidate("/switch ", "/switch <节点ID>", "SimpleCLI 命令",
                    "切换对话节点（默认不改文件；加 --workspace 预览并确认联动恢复；离开分支有内容时可选择生成摘要）",
                    null, null, true));
            return true;
        }
        String payload = input.length() <= 8 ? "" : input.substring(8);
        String[] parts = payload.trim().isEmpty() ? new String[0] : payload.trim().split("\\s+");
        if (parts.length == 0
                || (parts.length == 1 && payload.endsWith(" "))) {
            addMatching(candidates, "切换选项", "", option("--workspace", "预览并确认后切换对话和项目文件"));
        } else if (parts.length == 1 && "--workspace".startsWith(parts[0])) {
            addMatching(candidates, "切换选项", parts[0],
                    option("--workspace", "预览并确认后切换对话和项目文件"));
        } else if (parts.length == 2 && parts[1].startsWith("--")) {
            addMatching(candidates, "切换选项", parts[1],
                    option("--workspace", "预览并确认后切换对话和项目文件"));
        }
        return true;
    }

    private boolean completeSnapshot(String input, List<Candidate> candidates) {
        if (!input.equalsIgnoreCase("/snapshot") && !input.regionMatches(true, 0, "/snapshot ", 0, 10)) {
            return false;
        }
        String payload = input.length() <= 10 ? "" : input.substring(10);
        addMatching(candidates, "快照", payload,
                option("status", "查看 Side-Git 快照状态"),
                option("clean", "清理当前项目快照"));
        return true;
    }

    private boolean completeRecovery(String input, List<Candidate> candidates) {
        if (!input.equalsIgnoreCase("/recovery") && !input.regionMatches(true, 0, "/recovery ", 0, 10)) {
            return false;
        }
        String payload = input.length() <= 10 ? "" : input.substring(10);
        addMatching(candidates, "恢复", payload,
                option("inspect ", "只读查看单条待恢复记录详情"),
                option("undo ", "预览并本地输入 yes 后受限撤销"),
                option("rescan", "修复后重新检查"));
        return true;
    }

    private void completeImagePath(ParsedLine line, List<Candidate> candidates) {
        String word = line.word() == null ? "" : line.word();
        String prefix = word.substring("@image:".length());
        boolean angle = prefix.startsWith("<");
        String pathPrefix = angle ? prefix.substring(1) : prefix;
        for (Candidate candidate : localPathCandidates(pathPrefix, "图片路径")) {
            String value = angle ? "@image:<" + candidate.value() : "@image:" + candidate.value();
            candidates.add(new Candidate(value, value, candidate.group(), candidate.descr(), null, null, true));
        }
    }

    private void completeLocalPathMention(ParsedLine line, List<Candidate> candidates) {
        String word = line.word() == null ? "" : line.word();
        if (!word.startsWith("@") || word.startsWith("@image:") || word.startsWith("@clipboard")) {
            return;
        }
        String prefix = word.substring(1);
        if (prefix.contains(":")) {
            return;
        }
        boolean angle = prefix.startsWith("<");
        String pathPrefix = angle ? prefix.substring(1) : prefix;
        for (Candidate candidate : localPathCandidates(pathPrefix, "本地路径")) {
            String value = angle ? "@<" + candidate.value() : "@" + candidate.value();
            candidates.add(new Candidate(value, value, candidate.group(), candidate.descr(), null, null, true));
        }
    }

    private void addServerCandidates(List<Candidate> candidates, String prefix) {
        List<String> servers = resourceSupplier.get().stream()
                .map(McpResourceDescriptor::serverName)
                .filter(name -> name != null && !name.isBlank())
                .distinct()
                .sorted()
                .toList();
        for (String server : servers) {
            if (matches(server, prefix)) {
                candidates.add(new Candidate(server, server, "MCP server", "来自 resource cache", null, null, true));
            }
        }
    }

    private void addSkillCandidates(List<Candidate> candidates, String prefix) {
        for (Skill skill : skillSupplier.get()) {
            if (skill == null || !matches(skill.name(), prefix)) {
                continue;
            }
            candidates.add(new Candidate(
                    skill.name(),
                    skill.name(),
                    "Skill",
                    skill.description(),
                    null,
                    null,
                    true
            ));
        }
    }

    private static List<Candidate> localPathCandidates(String prefix, String group) {
        java.nio.file.Path base;
        String filePrefix;
        if (prefix == null || prefix.isBlank()) {
            base = java.nio.file.Path.of(".");
            filePrefix = "";
        } else {
            java.nio.file.Path typed = java.nio.file.Path.of(prefix);
            base = typed.getParent() == null ? java.nio.file.Path.of(".") : typed.getParent();
            filePrefix = typed.getFileName() == null ? "" : typed.getFileName().toString();
        }
        if (!java.nio.file.Files.isDirectory(base)) {
            return List.of();
        }
        List<Candidate> result = new ArrayList<>();
        try (var stream = java.nio.file.Files.list(base)) {
            stream.sorted().limit(50).forEach(path -> {
                String name = path.getFileName().toString();
                if (!name.startsWith(filePrefix)) {
                    return;
                }
                boolean dir = java.nio.file.Files.isDirectory(path);
                String value = base.equals(java.nio.file.Path.of("."))
                        ? name
                        : base.resolve(name).toString();
                if (dir) {
                    value += java.io.File.separator;
                }
                result.add(new Candidate(value, value, group, dir ? "目录" : "文件", null, null, !dir));
            });
        } catch (Exception ignored) {
            return List.of();
        }
        return result;
    }

    private static CommandOption option(String value, String description) {
        return new CommandOption(value, description, null);
    }

    private static CommandOption option(String value, String description, String display) {
        return new CommandOption(value, description, display);
    }

    private static void addMatching(List<Candidate> candidates, String group, String prefix, CommandOption... options) {
        for (CommandOption option : options) {
            if (matches(option.value(), prefix)) {
                candidates.add(new Candidate(
                        option.value(),
                        option.display() == null ? option.value().trim() : option.display(),
                        group,
                        option.description(),
                        null,
                        null,
                        option.value().endsWith(" ")
                ));
            }
        }
    }

    private static boolean matches(String value, String prefix) {
        return prefix == null || prefix.isBlank() || value.toLowerCase().startsWith(prefix.toLowerCase());
    }

    private record CommandOption(String value, String description, String display) {
    }
}
