package com.simplecli.cli;

import com.simplecli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * P2 回归：/index 只记录独立的 RAG 索引目标，不改动工作区（分层重构计划书第 8 页
 * 「将索引目标与工作区分开」）。修复前 /index 把 ToolRegistry 和 MemoryManager 的
 * 项目路径一起搬到索引目录，文件写入、命令、记忆与回滚全部跟着越出原项目。
 */
class MainIndexSelectionTest {

    @Test
    void indexSelectionRecordsTargetWithoutMovingWorkspace(@TempDir Path workspace,
                                                           @TempDir Path otherProject) {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(workspace.toString());
        String expected = otherProject.toAbsolutePath().normalize().toString();

        String target = InteractiveCliSession.applyIndexSelection(otherProject.toString(), registry);

        assertEquals(expected, target, "返回的索引目标应是请求的目录");
        assertEquals(expected, registry.ragIndexTarget(), "索引目标记录在独立索引位上");
        assertEquals(workspace.toString(), registry.getProjectPath(), "/index 不得改动工作区");
    }

    /** 索引失败（路径不存在）必须保留先前选择。 */
    @Test
    void missingIndexTargetKeepsPreviousSelection(@TempDir Path workspace, @TempDir Path otherProject) {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(workspace.toString());
        String chosen = InteractiveCliSession.applyIndexSelection(otherProject.toString(), registry);

        String kept = InteractiveCliSession.applyIndexSelection(otherProject.resolve("definitely-missing").toString(), registry);

        assertEquals(chosen, kept, "索引失败必须保留先前的索引目标");
        assertEquals(chosen, registry.ragIndexTarget());
        assertEquals(workspace.toString(), registry.getProjectPath());
    }
}
