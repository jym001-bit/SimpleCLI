package com.simplecli.context;

/** 一次上下文压缩的触发原因，写入会话记录与指标时使用稳定的小写名字。 */
public enum CompactionReason {
    /** 正常对话占用达到主动压缩阈值。 */
    THRESHOLD,
    /** 模型请求因上下文溢出失败，或输出因长度上限被截断后的被动恢复。 */
    OVERFLOW,
    /** 用户手动执行 /compact。 */
    MANUAL;

    public String wireName() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
