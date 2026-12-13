package com.simplecli.tool;

import com.simplecli.policy.PathGuard;
import com.simplecli.policy.PolicyException;
import com.simplecli.rag.CodeRetriever;
import com.simplecli.rag.SearchResultFormatter;
import com.simplecli.rag.VectorStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** 项目模板生成，以及在已选索引里做语义检索。 */
final class ProjectTools {
    private ProjectTools() {}

    static String create(PathGuard pathGuard, Map<String, String> args) {
        String name = args.get("name");
        String type = args.get("type");
        Path projectRoot = pathGuard.resolveSafe(name);
        WriteCoordinator coordinator = WriteCoordinator.forRoot(pathGuard.getRootPath());
        try {
            // 模板生成期间阻止快照恢复，记录每个模板文件的写入版本。
            return coordinator.withFileLock(projectRoot, () -> {
                Files.createDirectories(pathGuard.resolveSafe(projectRoot.toString()));
                switch (type.toLowerCase()) {
                    case "java" -> {
                        Files.createDirectories(pathGuard.resolveSafe(projectRoot.resolve("src/main/java").toString()));
                        Files.createDirectories(pathGuard.resolveSafe(projectRoot.resolve("src/main/resources").toString()));
                        writeTemplate(pathGuard, coordinator, projectRoot.resolve("pom.xml"),
                                String.format("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                                        "<project>\n" +
                                        "    <modelVersion>4.0.0</modelVersion>\n" +
                                        "    <groupId>com.example</groupId>\n" +
                                        "    <artifactId>%s</artifactId>\n" +
                                        "    <version>1.0</version>\n" +
                                        "</project>", name));
                    }
                    case "python" -> {
                        Files.createDirectories(pathGuard.resolveSafe(projectRoot.resolve(name).toString()));
                        writeTemplate(pathGuard, coordinator, projectRoot.resolve("main.py"), "# 主程序入口\n");
                        writeTemplate(pathGuard, coordinator, projectRoot.resolve("requirements.txt"), "# 依赖列表\n");
                    }
                    case "node" -> writeTemplate(pathGuard, coordinator, projectRoot.resolve("package.json"),
                            String.format("{\"name\": \"%s\", \"version\": \"1.0.0\"}", name));
                }
                return "项目已创建: " + name + " (类型: " + type + ")";
            });
        } catch (PolicyException e) {
            throw e;
        } catch (Exception e) {
            return "创建项目失败: " + e.getMessage();
        }
    }

    private static void writeTemplate(PathGuard guard, WriteCoordinator coordinator, Path target, String content)
            throws IOException {
        coordinator.writeAtomically(guard.resolveSafe(target.toString()), content, StandardCharsets.UTF_8);
    }

    static String search(String indexPath, Map<String, String> args) {
        String query = args.get("query");
        int topK = 5;
        try {
            if (args.containsKey("top_k")) {
                topK = Integer.parseInt(args.get("top_k"));
            }
        } catch (NumberFormatException ignored) {
        }
        topK = Math.max(1, Math.min(topK, 30));

        // 检索读独立的索引目标（/index 记录），没有时跟随项目路径
        try (CodeRetriever retriever = new CodeRetriever(indexPath)) {
            var stats = retriever.getStats();
            if (stats.chunkCount() == 0) {
                return "代码库尚未索引，请先使用 /index 命令索引当前项目。";
            }

            List<VectorStore.SearchResult> results = retriever.hybridSearch(query, topK);
            if (results.isEmpty()) {
                return "未找到与查询相关的代码。";
            }

            return SearchResultFormatter.formatForTool(query, results);
        } catch (Exception e) {
            return "代码检索失败: " + e.getMessage();
        }
    }
}
