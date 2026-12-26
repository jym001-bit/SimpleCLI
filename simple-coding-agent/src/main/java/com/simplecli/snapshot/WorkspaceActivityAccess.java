package com.simplecli.snapshot;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 进程内工作区状态的公开访问点。
 * WorkspaceActivity 本身是 snapshot 包内共享状态；CLI 和后台任务管理器需要按扫描结论
 * 开闸/阻塞、并在领取前登记运行中的后台任务时经由此类访问同一实例，避免复制状态或反射。
 */
public final class WorkspaceActivityAccess {
    private WorkspaceActivityAccess() {
    }

    public enum ScanState {
        CLEAN, PENDING, FAILED
    }

    public static WorkspaceActivityView forProject(Path projectRoot) {
        WorkspaceActivity activity = WorkspaceActivity.forRoot(projectRoot);
        return new WorkspaceActivityView() {
            @Override
            public ScanState scanState() {
                return ScanState.valueOf(activity.scanState().name());
            }

            @Override
            public String diagnostic() {
                return activity.scanDiagnostic();
            }

            @Override
            public String admissionDeniedReason() {
                return activity.taskAdmissionDeniedReason();
            }
        };
    }

    /**
     * 后台任务领取前登记：检查中、待恢复、恢复中或旧恢复进行时返回 null。
     * 成功返回的票据必须在领取失败/任务真实结束后关闭；空闲 Worker 不得持有。
     */
    public static BackgroundTicket tryBeginBackgroundTask(Path projectRoot) {
        WorkspaceActivity activity = WorkspaceActivity.forRoot(projectRoot);
        if (!activity.tryBeginBackgroundTask()) {
            return null;
        }
        return new BackgroundTicket(activity);
    }

    /**
     * 准入判断：先看本进程扫描/恢复状态，再直接只读复核磁盘上的待恢复记录目录。
     * 其他 JVM 新产生的待恢复记录不会更新本进程缓存，领取新任务或破坏性操作前
     * 必须重新核对磁盘；无法确认目录状态时保守拒绝。
     *
     * @return null 表示允许；否则为可诊断拒绝原因
     */
    public static String admissionDeniedReason(Path projectRoot) {
        if (projectRoot == null) {
            return null;
        }
        String inProcess = WorkspaceActivity.forRoot(projectRoot).taskAdmissionDeniedReason();
        if (inProcess != null && !inProcess.isBlank()) {
            return inProcess;
        }
        return diskAdmissionDeniedReason(projectRoot);
    }

    /**
     * 只读检查磁盘上的待恢复记录目录，不创建文件、不清理、不跟随链接。
     * 与 CLI 完整扫描共用 PendingDirectoryInspector 的逐级检查：只有明确不存在或
     * 各级均为普通目录且完整枚举为空才放行；任一层级异常、属性/打开/枚举失败、
     * 不安全链接、异常条目或任意待恢复条目都返回可诊断拒绝原因。
     */
    public static String diskAdmissionDeniedReason(Path projectRoot) {
        if (projectRoot == null) {
            return null;
        }
        PendingDirectoryInspector.Inspection inspection =
                new PendingDirectoryInspector(projectRoot).inspect();
        if (inspection.status() == PendingDirectoryInspector.DirectoryStatus.UNVERIFIABLE) {
            return cannotVerifyDisk(inspection.failureDiagnostic());
        }
        if (!inspection.hasEntries()) {
            return null;
        }
        return "当前项目存在未完成的文件恢复记录（" + String.join(", ", inspection.entryNames())
                + "），后台/HTTP 任务拒绝运行；请在默认本地交互式 CLI 中执行 /recovery 查看并处理"
                + "（受限撤销需要本地终端确认）";
    }

    private static String cannotVerifyDisk(String detail) {
        return "无法确认当前目录的待恢复记录状态（" + detail
                + "），后台/HTTP 任务拒绝运行；请先修复目录权限或记录后重试，"
                + "或前往默认本地交互式 CLI 执行 /recovery rescan";
    }

    /** 后台任务运行票据：关闭时递减运行计数，可重复关闭。 */
    public static final class BackgroundTicket implements AutoCloseable {
        private final WorkspaceActivity activity;
        private final AtomicBoolean closed = new AtomicBoolean();

        private BackgroundTicket(WorkspaceActivity activity) {
            this.activity = activity;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                activity.endBackgroundTask();
            }
        }
    }

    /** 只读视图：不暴露进程内互斥操作，只供任务准入判断。 */
    public interface WorkspaceActivityView {
        ScanState scanState();

        String diagnostic();

        /** 空字符串表示允许后台任务领取；非空为拒绝原因。 */
        String admissionDeniedReason();
    }
}
