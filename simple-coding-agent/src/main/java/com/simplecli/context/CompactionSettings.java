package com.simplecli.context;

import java.util.Locale;

/**
 * 上下文压缩配置。
 *
 * <p>参考 Pi 的 {@code reserveTokens}/{@code keepRecentTokens} 思路：前者表示给模型输出和
 * 安全缓冲预留的空间，后者表示按 token 目标保留的最近上下文。默认值沿用 Pi 的 16384 / 20000，
 * 但会按当前模型窗口自动收紧，避免 8k、16k 小窗口模型因为默认值过大而永远无法触发压缩。</p>
 *
 * <p>与旧 {@link ContextProfile} 的关系：旧的触发公式已经为 128k/200k/1M 等窗口预留了
 * 33k（20k 摘要输出 + 13k 缓冲）。默认配置下保留这份更保守的预留，所以升级后既有窗口的
 * 触发阈值不变；只有用户把 {@code reserveTokens} 配得比旧预留更大时，阈值才会提前。</p>
 */
public record CompactionSettings(
        boolean autoCompactionEnabled,
        boolean overflowRecoveryEnabled,
        int reserveTokens,
        int keepRecentTokens
) {
    public static final int DEFAULT_RESERVE_TOKENS = 16_384;
    public static final int DEFAULT_KEEP_RECENT_TOKENS = 20_000;

    public static final String AUTO_COMPACTION_PROPERTY = "simplecli.compaction.enabled";
    public static final String AUTO_COMPACTION_ENV = "SIMPLECLI_COMPACTION_ENABLED";
    public static final String OVERFLOW_RECOVERY_PROPERTY = "simplecli.overflow.recovery.enabled";
    public static final String OVERFLOW_RECOVERY_ENV = "SIMPLECLI_OVERFLOW_RECOVERY_ENABLED";
    public static final String RESERVE_TOKENS_PROPERTY = "simplecli.compaction.reserve.tokens";
    public static final String RESERVE_TOKENS_ENV = "SIMPLECLI_COMPACTION_RESERVE_TOKENS";
    public static final String KEEP_RECENT_TOKENS_PROPERTY = "simplecli.compaction.keep.recent.tokens";
    public static final String KEEP_RECENT_TOKENS_ENV = "SIMPLECLI_COMPACTION_KEEP_RECENT_TOKENS";

    private static final int MIN_WINDOW = 8_000;

    public CompactionSettings {
        reserveTokens = reserveTokens > 0 ? reserveTokens : DEFAULT_RESERVE_TOKENS;
        keepRecentTokens = keepRecentTokens > 0 ? keepRecentTokens : DEFAULT_KEEP_RECENT_TOKENS;
    }

    public static CompactionSettings defaults() {
        return new CompactionSettings(true, true, DEFAULT_RESERVE_TOKENS, DEFAULT_KEEP_RECENT_TOKENS);
    }

    public static CompactionSettings fromConfiguration() {
        boolean auto = readBoolean(AUTO_COMPACTION_PROPERTY, AUTO_COMPACTION_ENV, true);
        boolean overflow = readBoolean(OVERFLOW_RECOVERY_PROPERTY, OVERFLOW_RECOVERY_ENV, true);
        int reserve = readInt(RESERVE_TOKENS_PROPERTY, RESERVE_TOKENS_ENV, DEFAULT_RESERVE_TOKENS);
        int keepRecent = readInt(KEEP_RECENT_TOKENS_PROPERTY, KEEP_RECENT_TOKENS_ENV, DEFAULT_KEEP_RECENT_TOKENS);
        return new CompactionSettings(auto, overflow, reserve, keepRecent);
    }

    public CompactionSettings withAutoCompactionEnabled(boolean enabled) {
        return new CompactionSettings(enabled, overflowRecoveryEnabled, reserveTokens, keepRecentTokens);
    }

    public CompactionSettings withOverflowRecoveryEnabled(boolean enabled) {
        return new CompactionSettings(autoCompactionEnabled, enabled, reserveTokens, keepRecentTokens);
    }

    public CompactionSettings withReserveTokens(int tokens) {
        return new CompactionSettings(autoCompactionEnabled, overflowRecoveryEnabled, tokens, keepRecentTokens);
    }

    public CompactionSettings withKeepRecentTokens(int tokens) {
        return new CompactionSettings(autoCompactionEnabled, overflowRecoveryEnabled, reserveTokens, tokens);
    }

    /**
     * 计算主动压缩阈值。
     *
     * <p>旧预留 {@code window - legacyTriggerTokens} 是安全下限；配置的 reserveTokens 会先被
     * 限制在窗口的 1/3 以内（小窗口下至少保留 1024 或窗口的 1/3，取较小值），再与旧预留取较大值。
     * 这样小窗口不会因为 16384 的默认预留而把阈值压到 0，大窗口默认行为也保持不变。</p>
     */
    public int triggerTokens(int window, int legacyTriggerTokens) {
        int safeWindow = Math.max(MIN_WINDOW, window);
        int legacyReserve = Math.max(0, safeWindow - legacyTriggerTokens);
        int adaptedReserve = Math.min(reserveTokens, Math.max(1024, safeWindow / 3));
        int effectiveReserve = Math.max(legacyReserve, adaptedReserve);
        int trigger = safeWindow - effectiveReserve;
        return Math.max(1000, Math.min(safeWindow - 1, trigger));
    }

    /** 按窗口和当前触发阈值收紧 keepRecentTokens，保证最近保留区不会挤占整个窗口。 */
    public int keepRecentTokensFor(int window, int triggerTokens) {
        int safeWindow = Math.max(MIN_WINDOW, window);
        int safeTrigger = Math.max(1, triggerTokens);
        int adaptiveCap = Math.max(1, Math.min(Math.max(1000, safeWindow / 4), Math.max(1, safeTrigger / 2)));
        return Math.max(1, Math.min(keepRecentTokens, adaptiveCap));
    }

    private static boolean readBoolean(String property, String env, boolean fallback) {
        String raw = configValue(property, env);
        if (raw == null) {
            return fallback;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if ("1".equals(normalized) || "true".equals(normalized)
                || "yes".equals(normalized) || "on".equals(normalized)) {
            return true;
        }
        if ("0".equals(normalized) || "false".equals(normalized)
                || "no".equals(normalized) || "off".equals(normalized)) {
            return false;
        }
        return fallback;
    }

    private static int readInt(String property, String env, int fallback) {
        String raw = configValue(property, env);
        if (raw == null) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String configValue(String property, String env) {
        String raw = System.getProperty(property);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(env);
        }
        return raw == null || raw.isBlank() ? null : raw;
    }
}
