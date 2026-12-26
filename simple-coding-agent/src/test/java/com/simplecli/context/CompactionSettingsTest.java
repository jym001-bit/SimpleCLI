package com.simplecli.context;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 压缩预算配置测试：默认值、开关、旧触发阈值兼容、小窗口自适应和 keepRecent 收紧。
 */
class CompactionSettingsTest {

    @Test
    void defaultsMatchConfiguredDefaultsAndLegacyTriggerThresholds() {
        CompactionSettings defaults = CompactionSettings.defaults();

        assertTrue(defaults.autoCompactionEnabled());
        assertTrue(defaults.overflowRecoveryEnabled());
        assertEquals(16_384, defaults.reserveTokens());
        assertEquals(20_000, defaults.keepRecentTokens());

        // 默认配置不能改变既有 128k / 200k 窗口的压缩触发线。
        for (int window : List.of(128_000, 200_000, 1_000_000)) {
            int legacyTrigger = ContextProfile.custom(window).compressionTriggerTokens();
            assertEquals(legacyTrigger, defaults.triggerTokens(window, legacyTrigger),
                    "默认配置下 window=" + window + " 的触发阈值应保持旧行为");
        }
    }

    @Test
    void largerReserveMovesTriggerEarlierWithinWindowCap() {
        CompactionSettings defaults = CompactionSettings.defaults();
        int window = 128_000;
        int legacyTrigger = ContextProfile.custom(window).compressionTriggerTokens();

        CompactionSettings larger = defaults.withReserveTokens(50_000);
        // reserve 会被窗口的 1/3 上限收紧到 42666，阈值因此提前到 85334。
        assertEquals(85_334, larger.triggerTokens(window, legacyTrigger));
        assertTrue(larger.triggerTokens(window, legacyTrigger) < legacyTrigger);
    }

    @Test
    void smallWindowsAdaptInsteadOfCollapsingTriggerToZero() {
        CompactionSettings defaults = CompactionSettings.defaults();
        int window = 8_000;
        int legacyTrigger = ContextProfile.custom(window).compressionTriggerTokens();

        int trigger = defaults.triggerTokens(window, legacyTrigger);

        assertEquals(5_000, trigger);
        assertTrue(trigger > 0);
        assertEquals(2_000, defaults.keepRecentTokensFor(window, trigger),
                "8k 小窗口的保留预算应被收紧到窗口的 1/4");
    }

    @Test
    void keepRecentTokensRespectsConfiguredValueAndTightensByWindow() {
        CompactionSettings defaults = CompactionSettings.defaults();
        int window = 16_000;
        int trigger = ContextProfile.custom(window).compressionTriggerTokens();

        assertEquals(10_000, trigger);
        assertEquals(4_000, defaults.keepRecentTokensFor(window, trigger),
                "16k 窗口下默认 20k 保留预算必须收紧");
        assertEquals(300, defaults.withKeepRecentTokens(300).keepRecentTokensFor(window, trigger),
                "配置更小的保留值不应被放大");
        assertEquals(4_000, defaults.withKeepRecentTokens(50_000).keepRecentTokensFor(window, trigger),
                "配置更大的保留值仍受窗口上限约束");
    }

    @Test
    void tinyWindowValuesClampToMinimumSupportedWindow() {
        CompactionSettings settings = new CompactionSettings(true, true, 100_000, 1);

        int trigger = settings.triggerTokens(1_000, 500);

        assertTrue(trigger >= 1_000);
        assertTrue(trigger < 8_000);
        assertTrue(settings.keepRecentTokensFor(1_000, trigger) <= 2_000);
        assertEquals(1, settings.keepRecentTokens());
    }

    @Test
    void constructorNormalizesNonPositiveValuesAndWithersKeepOtherFields() {
        CompactionSettings normalized = new CompactionSettings(false, false, 0, -5);

        assertEquals(CompactionSettings.DEFAULT_RESERVE_TOKENS, normalized.reserveTokens());
        assertEquals(CompactionSettings.DEFAULT_KEEP_RECENT_TOKENS, normalized.keepRecentTokens());
        assertFalse(normalized.autoCompactionEnabled());
        assertFalse(normalized.overflowRecoveryEnabled());
        assertEquals(new CompactionSettings(false, false, 16_384, 500),
                normalized.withKeepRecentTokens(500));
        assertFalse(normalized.withOverflowRecoveryEnabled(true).withAutoCompactionEnabled(true)
                .withAutoCompactionEnabled(false).autoCompactionEnabled());
    }

    @Test
    void fromConfigurationReadsSystemPropertiesWithSafeFallback() {
        String[] keys = {
                CompactionSettings.AUTO_COMPACTION_PROPERTY,
                CompactionSettings.OVERFLOW_RECOVERY_PROPERTY,
                CompactionSettings.RESERVE_TOKENS_PROPERTY,
                CompactionSettings.KEEP_RECENT_TOKENS_PROPERTY
        };
        List<String> previous = new ArrayList<>();
        for (String key : keys) {
            previous.add(System.getProperty(key));
        }
        try {
            System.setProperty(CompactionSettings.AUTO_COMPACTION_PROPERTY, "off");
            System.setProperty(CompactionSettings.OVERFLOW_RECOVERY_PROPERTY, "no");
            System.setProperty(CompactionSettings.RESERVE_TOKENS_PROPERTY, "8192");
            System.setProperty(CompactionSettings.KEEP_RECENT_TOKENS_PROPERTY, "4096");

            CompactionSettings configured = CompactionSettings.fromConfiguration();

            assertFalse(configured.autoCompactionEnabled());
            assertFalse(configured.overflowRecoveryEnabled());
            assertEquals(8_192, configured.reserveTokens());
            assertEquals(4_096, configured.keepRecentTokens());

            System.setProperty(CompactionSettings.AUTO_COMPACTION_PROPERTY, "not-a-boolean");
            System.setProperty(CompactionSettings.RESERVE_TOKENS_PROPERTY, "-10");
            CompactionSettings invalid = CompactionSettings.fromConfiguration();
            assertTrue(invalid.autoCompactionEnabled(), "非法布尔值应回退默认开启");
            assertEquals(CompactionSettings.DEFAULT_RESERVE_TOKENS, invalid.reserveTokens(),
                    "非法数字应回退默认值");
        } finally {
            for (int i = 0; i < keys.length; i++) {
                if (previous.get(i) == null) {
                    System.clearProperty(keys[i]);
                } else {
                    System.setProperty(keys[i], previous.get(i));
                }
            }
        }
    }
}
