package com.simplecli.cli;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/** 进程启动配置：终端环境、日志目录及配置值查找。 */
final class CliStartup {
    private static final String ENV_FILE = ".env";
    private static final String LOG_DIR_PROPERTY = "simplecli.log.dir";
    private static final String LOG_LEVEL_PROPERTY = "simplecli.log.level";
    private static final String LOG_MAX_HISTORY_PROPERTY = "simplecli.log.maxHistory";
    private static final String LOG_MAX_FILE_SIZE_PROPERTY = "simplecli.log.maxFileSize";
    private static final String LOG_TOTAL_SIZE_CAP_PROPERTY = "simplecli.log.totalSizeCap";
    private static final List<String> EMBEDDING_KEYS = List.of("EMBEDDING_PROVIDER", "EMBEDDING_MODEL",
            "EMBEDDING_BASE_URL", "EMBEDDING_API_KEY", "EMBEDDING_BATCH_SIZE");

    private CliStartup() {
    }

    static void configureAwtForCli() {
        if (!isMacOs()) {
            return;
        }
        System.setProperty("java.awt.headless", "true");
    }

    private static boolean isMacOs() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
    }

    static void configureLogging() {
        configureLogProperty(LOG_DIR_PROPERTY, "SIMPLECLI_LOG_DIR",
                Path.of(System.getProperty("user.home"), ".simplecli", "logs").toString());
        configureLogProperty(LOG_LEVEL_PROPERTY, "SIMPLECLI_LOG_LEVEL", "INFO");
        configureLogProperty(LOG_MAX_HISTORY_PROPERTY, "SIMPLECLI_LOG_MAX_HISTORY", "7");
        configureLogProperty(LOG_MAX_FILE_SIZE_PROPERTY, "SIMPLECLI_LOG_MAX_FILE_SIZE", "10MB");
        configureLogProperty(LOG_TOTAL_SIZE_CAP_PROPERTY, "SIMPLECLI_LOG_TOTAL_SIZE_CAP", "100MB");

        try {
            Files.createDirectories(Path.of(System.getProperty(LOG_DIR_PROPERTY)));
        } catch (IOException e) {
            System.err.println("⚠️ 创建日志目录失败: " + e.getMessage());
        }
    }

    static void configureEmbedding() {
        configureEmbedding(Path.of(ENV_FILE), Path.of(System.getProperty("user.home"), ENV_FILE));
    }

    // EmbeddingClient 读取环境变量和系统属性；启动时只补上 .env 提供的缺省值。
    static void configureEmbedding(Path projectEnv, Path homeEnv) {
        for (String key : EMBEDDING_KEYS) {
            if (isConfigured(System.getenv(key)) || isConfigured(System.getProperty(key))) {
                continue;
            }
            String value = Files.isRegularFile(projectEnv) ? readValueFromFile(projectEnv.toFile(), key) : null;
            if (!isConfigured(value) && Files.isRegularFile(homeEnv)) {
                value = readValueFromFile(homeEnv.toFile(), key);
            }
            if (isConfigured(value)) {
                System.setProperty(key, value);
            }
        }
    }

    private static boolean isConfigured(String value) {
        return value != null && !value.isBlank();
    }

    private static void configureLogProperty(String propertyName, String envKey, String defaultValue) {
        String configuredValue = System.getProperty(propertyName);
        if (configuredValue == null || configuredValue.isBlank()) {
            configuredValue = loadConfigValue(envKey, defaultValue);
        }
        if (configuredValue != null && !configuredValue.isBlank()) {
            if (LOG_DIR_PROPERTY.equals(propertyName)) {
                configuredValue = expandHome(configuredValue.trim());
            }
            System.setProperty(propertyName, configuredValue.trim());
        }
    }

    private static String expandHome(String value) {
        if (value == null || value.isBlank()) {
            return value;
        }
        if (value.equals("~")) {
            return System.getProperty("user.home");
        }
        if (value.startsWith("~/")) {
            return Path.of(System.getProperty("user.home"), value.substring(2)).toString();
        }
        return value;
    }

    static String loadConfigValue(String key, String defaultValue) {
        String sysValue = System.getProperty(key);
        if (sysValue != null && !sysValue.isBlank()) {
            return sysValue.trim();
        }

        String envValue = System.getenv(key);
        if (envValue != null && !envValue.isBlank()) {
            return envValue.trim();
        }

        File currentEnv = new File(ENV_FILE);
        if (currentEnv.exists()) {
            String value = readValueFromFile(currentEnv, key);
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }

        File homeEnv = new File(System.getProperty("user.home"), ENV_FILE);
        if (homeEnv.exists()) {
            String value = readValueFromFile(homeEnv, key);
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }

        return defaultValue;
    }

    private static String readValueFromFile(File file, String key) {
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith(key + "=")) {
                    return line.substring((key + "=").length()).trim();
                }
            }
        } catch (IOException e) {
            System.err.println("读取 .env 文件失败: " + e.getMessage());
        }
        return null;
    }
}
