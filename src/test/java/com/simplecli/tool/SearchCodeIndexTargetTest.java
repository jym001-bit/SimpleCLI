package com.simplecli.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.simplecli.rag.CodeChunk;
import com.simplecli.rag.VectorStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2 回归：从项目 A（工作区）索引/检索项目 B 时，search_code 读独立记录的索引目标，
 * 普通文件工具仍遵守 A 的路径限制（分层重构计划书第 8 页「将索引目标与工作区分开」）。
 * 修复前 /index 靠把工作区整个搬到 B 来让检索生效。
 */
class SearchCodeIndexTargetTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void searchCodeReadsRecordedTargetWhileFileToolsStayInWorkspace(@TempDir Path workspace,
                                                                    @TempDir Path indexedProject,
                                                                    @TempDir Path ragDir)
            throws Exception {
        String oldRagDir = System.getProperty("simplecli.rag.dir");
        String oldEmbeddingUrl = System.getProperty("EMBEDDING_BASE_URL");
        System.setProperty("simplecli.rag.dir", ragDir.toString());
        // 语义向量走一个必然拒绝连接的本地端口：测试不依赖也不调用任何真实嵌入服务
        System.setProperty("EMBEDDING_BASE_URL", "http://127.0.0.1:1");
        try {
            // 给“另一个项目”播种一份现成索引
            try (VectorStore store = new VectorStore(indexedProject.toString())) {
                store.insertChunks(List.of(new VectorStore.CodeChunkEntry(
                        CodeChunk.classChunk("UserService.java", "UserService",
                                "public class UserService { }", 1, 1),
                        new float[]{1.0f})));
            }
            ToolRegistry registry = new ToolRegistry();
            registry.setProjectPath(workspace.toString());
            registry.setRagIndexTarget(indexedProject.toString());

            ToolOutput result = registry.executeToolOutput("search_code",
                    MAPPER.writeValueAsString(Map.of("query", "UserService")));
            assertFalse(result.text().contains("尚未索引"),
                    "search_code 应读独立索引目标（B 已有索引），而不是无索引的工作区 A。实际: "
                            + result.text());

            // 模型从检索结果里拿到 B 的路径后，普通文件工具仍遵守 A 的路径限制
            ToolOutput write = registry.executeToolOutput("write_file",
                    MAPPER.writeValueAsString(Map.of(
                            "path", indexedProject.resolve("leak.txt").toString(),
                            "content", "must not escape workspace")));
            assertFalse(write.successful(), "写入不得越出工作区 A");
            assertTrue(write.text().toLowerCase().contains("拒绝")
                            || write.text().contains("PathGuard")
                            || write.text().contains("outside"),
                    "应报告路径越界。实际: " + write.text());
        } finally {
            restore("simplecli.rag.dir", oldRagDir);
            restore("EMBEDDING_BASE_URL", oldEmbeddingUrl);
        }
    }

    private static void restore(String key, String old) {
        if (old == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, old);
        }
    }
}
