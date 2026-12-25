package com.simplecli.cli;

import com.simplecli.agent.Agent;
import com.simplecli.snapshot.WorkspaceRestoreService;
import com.simplecli.snapshot.WorkspaceRestoreService.PendingScan;

import java.io.IOException;

/**
 * /recovery 的解析、展示与确认层。文件逻辑留在 WorkspaceRestoreService，本类不直接
 * 操作项目文件或备份。仅默认本地交互式 CLI 开放；参数缺失、额外参数、非法 ID、
 * 路径分隔符、未知子命令都在本地给用法，不进入模型。
 */
final class RecoveryCommandHandler {
    private RecoveryCommandHandler() {
    }

    record Result(String output, boolean taskAdmissionChanged) {
        static Result message(String output) {
            return new Result(output, false);
        }
    }

    @FunctionalInterface
    interface Confirmation {
        /** 展示预览并只在本地明确输入 yes 时返回 true。 */
        boolean confirm(String previewAndPrompt);
    }

    static Result handle(Agent agent, String payload, WorkspaceRestoreService restoreService,
                         Confirmation confirmation) {
        String normalized = payload == null ? "" : payload.trim();
        if (normalized.isEmpty()) {
            return listOverview(restoreService);
        }
        String[] tokens = normalized.split("\\s+");
        String sub = tokens[0].toLowerCase(java.util.Locale.ROOT);
        if ("inspect".equals(sub)) {
            if (tokens.length != 2) {
                return Result.message("❌ 用法: /recovery inspect <operationId>\n"
                        + "   使用完整操作 ID；不支持模糊匹配\n");
            }
            return Result.message(safeInspect(restoreService, tokens[1]));
        }
        if ("undo".equals(sub)) {
            if (tokens.length != 2) {
                return Result.message("❌ 用法: /recovery undo <operationId>\n"
                        + "   使用完整操作 ID；不支持模糊匹配\n");
            }
            return undo(agent, restoreService, tokens[1], confirmation);
        }
        if ("rescan".equals(sub)) {
            if (tokens.length != 1) {
                return Result.message("❌ 用法: /recovery rescan（不接受额外参数）\n");
            }
            return rescan(agent, restoreService);
        }
        return Result.message("❌ 未知子命令: " + tokens[0] + "\n"
                + "用法:\n"
                + "  /recovery                    查看当前项目的待恢复记录\n"
                + "  /recovery inspect <operationId>  查看单条记录详情\n"
                + "  /recovery undo <operationId>     预览并本地确认后受限撤销\n"
                + "  /recovery rescan             修复后重新检查\n");
    }

    private static Result listOverview(WorkspaceRestoreService restoreService) {
        if (restoreService == null) {
            return Result.message("❌ 当前会话没有可用的恢复服务\n");
        }
        PendingScan scan;
        String scanStateNote = "";
        try {
            scan = restoreService.listPendingOverview();
        } catch (IOException | RuntimeException failure) {
            return Result.message("❌ 扫描待恢复记录失败: " + safeText(failure.getMessage())
                    + "\n   已保持阻塞；请修复目录权限后执行 /recovery rescan\n");
        }
        switch (scan.state()) {
            case CLEAN -> {
                return Result.message("✅ 当前项目没有未完成的文件恢复记录。\n");
            }
            case PENDING -> scanStateNote = "PENDING";
            case FAILED -> scanStateNote = "FAILED（扫描不完整，仅可只读查看或重扫）";
        }
        StringBuilder out = new StringBuilder();
        out.append("🔄 工作区恢复状态: ").append(scanStateNote).append('\n');
        for (WorkspaceRestoreService.PendingRecordStatus record : scan.records()) {
            out.append("   - ").append(record.operationId())
                    .append("  来源状态 ").append(record.sourceStatus())
                    .append(" · 记录状态 ").append(record.recordStatus().isBlank() ? "?"
                            : record.recordStatus())
                    .append(" · 影响 ").append(record.changeCount()).append(" 个文件");
            if (record.createdAtMillis() > 0) {
                out.append(" · 创建于 ")
                        .append(java.time.Instant.ofEpochMilli(record.createdAtMillis()));
            }
            out.append('\n');
            if (record.backupText() != null && !record.backupText().isBlank()
                    && ("UNCOMMITTED".equals(record.sourceStatus())
                    || "UNKNOWN".equals(record.sourceStatus())
                    || record.sourceStatus().startsWith("unknown"))) {
                out.append("     备份: ").append(record.backupText())
                        .append(record.backupAvailable() ? "（可用）" : "（不可用）").append('\n');
            }
            if (scan.state() == com.simplecli.snapshot.WorkspaceRestoreService.PendingScanState.FAILED) {
                out.append("     建议: /recovery inspect ").append(record.operationId())
                        .append(" 只读查看；修复后 /recovery rescan（扫描不完整时禁止撤销）\n");
            } else if ("UNCOMMITTED".equals(record.sourceStatus())) {
                out.append("     建议: /recovery inspect ").append(record.operationId())
                        .append("，确认后 /recovery undo ").append(record.operationId()).append('\n');
            } else if ("UNKNOWN".equals(record.sourceStatus())
                    || record.sourceStatus().startsWith("unknown")) {
                out.append("     建议: 修复来源会话日志后 /recovery rescan\n");
            } else {
                out.append("     建议: /recovery rescan 收尾已结束的记录\n");
            }
        }
        for (String unresolved : scan.unresolvedOperationIds()) {
            if (scan.records().stream().noneMatch(r -> r.operationId().equals(unresolved))) {
                out.append("   - ").append(unresolved).append("  记录无法读取或校验，已保留\n");
            }
        }
        for (String diagnostic : scan.diagnostics()) {
            out.append("   ⚠ ").append(diagnostic).append('\n');
        }
        out.append("   处理: 不会自动重做或撤销；受限撤销只在本地终端输入 yes 后执行。\n");
        return Result.message(out.toString());
    }

    private static String safeInspect(WorkspaceRestoreService restoreService, String operationId) {
        if (!operationId.matches("[A-Za-z0-9_-]+") || operationId.contains("/")
                || operationId.contains("\\") || operationId.contains("..")) {
            return "❌ 操作 ID 不合法（只允许字母、数字、下划线和连字符）: " + operationId + "\n"
                    + "   用法: /recovery inspect <operationId>\n";
        }
        if (restoreService == null) {
            return "❌ 当前会话没有可用的恢复服务\n";
        }
        try {
            return restoreService.inspectPendingRecord(operationId);
        } catch (RuntimeException failure) {
            return "❌ 查看待恢复记录失败: " + safeText(failure.getMessage()) + "\n";
        }
    }

    private static Result undo(Agent agent, WorkspaceRestoreService restoreService,
                               String operationId, Confirmation confirmation) {
        if (!operationId.matches("[A-Za-z0-9_-]+") || operationId.contains("/")
                || operationId.contains("\\") || operationId.contains("..")) {
            return Result.message("❌ 操作 ID 不合法（只允许字母、数字、下划线和连字符）: "
                    + operationId + "\n   用法: /recovery undo <operationId>\n");
        }
        if (restoreService == null) {
            return Result.message("❌ 当前会话没有可用的恢复服务，未修改任何文件\n");
        }
        WorkspaceRestoreService.UndoPreview preview = restoreService.previewUndo(operationId);
        if (!preview.allowed() || preview.confirmation() == null) {
            return Result.message(preview.render().isEmpty()
                    ? "❌ " + preview.blockReason() + "\n"
                    : preview.render() + "\n❌ 撤销被拒绝: " + preview.blockReason()
                    + "\n   对话、项目文件和当前节点均保持不变。\n");
        }
        if (confirmation == null) {
            return Result.message(preview.render()
                    + "\n❌ 需要本地交互终端明确确认，当前未确认，未修改任何文件。\n");
        }
        boolean confirmed;
        try {
            confirmed = confirmation.confirm(preview.render()
                    + "\n在本地终端输入 yes 确认执行受限撤销；其他任意输入取消（默认取消，不继承自动批准）> ");
        } catch (RuntimeException failure) {
            confirmed = false;
        }
        if (!confirmed) {
            return Result.message("已取消受限撤销：对话、项目文件和待恢复记录均保持不变。\n");
        }
        WorkspaceRestoreService.ApplyResult applied;
        try {
            applied = restoreService.recoverPendingWithUndo(agent, operationId,
                    preview.confirmation());
        } catch (RuntimeException failure) {
            return Result.message("❌ 受限撤销失败: " + safeText(failure.getMessage())
                    + "\n   对话保持原样；请重新 /recovery undo " + operationId + " 预览。\n");
        }
        if (!applied.success()) {
            return new Result("❌ 受限撤销未完成: " + applied.message()
                    + "\n   未解决的记录与备份已保留；请 /recovery inspect " + operationId
                    + " 查看冲突路径。\n", false);
        }
        return new Result("✅ " + applied.message() + "\n", true);
    }

    private static Result rescan(Agent agent, WorkspaceRestoreService restoreService) {
        if (restoreService == null) {
            return Result.message("❌ 当前会话没有可用的恢复服务\n");
        }
        WorkspaceRestoreService.ScanResult scan;
        try {
            scan = restoreService.scanPendingOnStartup(agent);
        } catch (RuntimeException failure) {
            return Result.message("❌ 重扫失败: " + safeText(failure.getMessage())
                    + "\n   已保持阻塞；请修复后再次执行 /recovery rescan\n");
        }
        String output = scan.output();
        if (output.isEmpty()) {
            return new Result("✅ 重扫完成：当前项目没有未完成的文件恢复记录。\n", true);
        }
        return new Result(output, true);
    }

    private static String safeText(String value) {
        if (value == null) {
            return "";
        }
        return value.replace('\n', ' ').replace('\r', ' ');
    }
}
