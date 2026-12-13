package com.simplecli.tool;

import com.simplecli.browser.BrowserConnector;
import com.simplecli.policy.PathGuard;
import com.simplecli.snapshot.RestoreResult;
import com.simplecli.snapshot.SnapshotService;

import java.io.IOException;
import java.util.Map;

import static com.simplecli.tool.ToolArguments.parseBoolean;
import static com.simplecli.tool.ToolArguments.parseInt;

/** 把工具参数转交给会话里的浏览器、记忆写入器和快照服务。 */
final class SessionTools {
    private SessionTools() {}

    static String connectBrowser(BrowserConnector connector) {
        return connector == null
                ? "浏览器连接器未初始化，无法自动切换 shared 模式"
                : connector.connectDefault();
    }

    static String disconnectBrowser(BrowserConnector connector) {
        return connector == null
                ? "浏览器连接器未初始化，无法切回 isolated 模式"
                : connector.disconnect();
    }

    static String browserStatus(BrowserConnector connector) {
        return connector == null
                ? "浏览器连接器未初始化，无法查看浏览器状态"
                : connector.status();
    }

    static String saveMemory(ToolRegistry.MemoryWriter memoryWriter, Map<String, String> args) {
        String fact = args.get("fact");
        if (fact == null || fact.isBlank()) {
            return "保存长期记忆失败: fact 不能为空";
        }
        if (memoryWriter == null) {
            return "保存长期记忆失败: 记忆保存器未初始化";
        }
        String normalized = fact.trim();
        String scope = "global".equalsIgnoreCase(args.get("scope")) ? "global" : "project";
        String replaceId = args.get("replace_id");
        boolean keepBoth = parseBoolean(args.get("keep_both"), false);
        String message = memoryWriter.write(normalized, scope,
                replaceId == null || replaceId.isBlank() ? null : replaceId.trim(), keepBoth);
        return message == null || message.isBlank()
                ? "💾 已保存到长期记忆(" + scope + "): " + normalized
                : message;
    }

    static String revert(PathGuard pathGuard, SnapshotService snapshotService, Map<String, String> args) {
        int offset = parseInt(args.get("offset"), 1);
        try {
            // 整项目恢复采用工作区独占策略：恢复期间阻塞所有经协调器的文件写入
            RestoreResult result = WriteCoordinator.forRoot(pathGuard.getRootPath()).withWorkspaceLock(() -> {
                try {
                    return snapshotService.restorePreTurn(Math.max(1, offset));
                } catch (IOException ioFailure) {
                    throw ioFailure;
                } catch (Exception restoreFailure) {
                    throw new IOException("恢复快照执行失败: " + restoreFailure.getMessage(), restoreFailure);
                }
            });
            return result.formatForCli();
        } catch (Exception e) {
            return "恢复快照失败: " + e.getMessage();
        }
    }
}
