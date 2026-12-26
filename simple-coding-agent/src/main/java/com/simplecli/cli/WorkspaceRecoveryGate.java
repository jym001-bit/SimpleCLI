package com.simplecli.cli;

import com.simplecli.snapshot.WorkspaceActivityAccess;

import java.nio.file.Path;

/**
 * 无界面执行（后台任务、HTTP Runtime API）的工作区未决状态准入门。
 * 独立进程不经过 InteractiveCliSession，必须自己按实际工作目录识别磁盘状态；
 * 不能把当前 CLI 的检查结果套到另一个根。运行被拒时返回明确可诊断结果，不发模型请求。
 */
final class WorkspaceRecoveryGate {
    private WorkspaceRecoveryGate() {
    }

    /**
     * 检查当前工作目录（后台/HTTP 的实际项目根）是否存在未完成的会话树恢复记录。
     *
     * @return null 表示允许运行；否则为拒绝原因（可诊断文本）
     */
    static String checkCurrentDirectory() {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        return checkProjectRoot(root);
    }

    static String checkProjectRoot(Path projectRoot) {
        if (projectRoot == null) {
            return null;
        }
        // 与后台 Worker 领取前的磁盘复核、CLI 完整扫描共用同一份只读判定
        // （PendingDirectoryInspector 逐级检查 .simplecli/session-tree/pending），避免入口结论不一致。
        return WorkspaceActivityAccess.diskAdmissionDeniedReason(projectRoot);
    }
}
