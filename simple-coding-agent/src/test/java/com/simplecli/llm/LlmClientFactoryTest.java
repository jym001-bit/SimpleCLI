package com.simplecli.llm;

import com.simplecli.config.LlmClientFactory;
import com.simplecli.config.SimpleCliConfig;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

class LlmClientFactoryTest {

    @Test
    void freshConfigPrefersDeepSeekFlash() {
        SimpleCliConfig config = new SimpleCliConfig();
        config.getProviders().put("glm", new SimpleCliConfig.ProviderConfig("test-glm-key", null, null));
        config.getProviders().put("deepseek", new SimpleCliConfig.ProviderConfig("test-deepseek-key", null, null));

        LlmClient client = LlmClientFactory.createFromConfig(config);

        assertEquals("deepseek", config.getDefaultProvider());
        // 具体模型可能被本机 .env 的 DEEPSEEK_MODEL 覆盖，这里只断言选中的 provider
        assertInstanceOf(DeepSeekClient.class, client);
        assertEquals("deepseek", client.getProviderName());
    }

    @Test
    void createsGlm5vTurboClientWithMultimodalEndpoint() {
        SimpleCliConfig config = new SimpleCliConfig();
        config.getProviders().put("glm",
                new SimpleCliConfig.ProviderConfig("test-glm-key", null, "glm-5v-turbo"));

        LlmClient client = LlmClientFactory.create("glm", config);

        GLMClient glmClient = assertInstanceOf(GLMClient.class, client);
        assertEquals("glm", glmClient.getProviderName());
        assertEquals("glm-5v-turbo", glmClient.getModelName());
        assertEquals("https://open.bigmodel.cn/api/paas/v4/chat/completions", glmClient.getApiUrl());
    }

    @Test
    void createsStepClientFromConfiguredProvider() {
        SimpleCliConfig config = new SimpleCliConfig();
        config.getProviders().put("step",
                new SimpleCliConfig.ProviderConfig("test-step-key", null, "step-3.5-flash-2603"));

        LlmClient client = LlmClientFactory.create("step", config);

        StepClient stepClient = assertInstanceOf(StepClient.class, client);
        assertEquals("step", stepClient.getProviderName());
        assertEquals("step-3.5-flash-2603", stepClient.getModelName());
        assertEquals(256_000, stepClient.maxContextWindow());
        assertEquals(expectedStepChatUrl(config.getBaseUrl("step")), stepClient.getApiUrl());
    }

    @Test
    void createsHunyuanClientFromHy4AliasAndConfiguredProvider() {
        SimpleCliConfig config = new SimpleCliConfig();
        config.getProviders().put("hunyuan",
                new SimpleCliConfig.ProviderConfig(
                        "test-hunyuan-key",
                        "https://tokenhub.tencentmaas.com/v1",
                        "hy4-preview"));

        LlmClient client = LlmClientFactory.create("hy4", config);
        LlmClient previewAliasClient = LlmClientFactory.create("hy4-preview", config);

        HunyuanClient hunyuanClient = assertInstanceOf(HunyuanClient.class, client);
        assertInstanceOf(HunyuanClient.class, previewAliasClient);
        assertEquals("hunyuan", hunyuanClient.getProviderName());
        assertEquals("hy4-preview", hunyuanClient.getModelName());
        assertEquals("https://tokenhub.tencentmaas.com/v1/chat/completions", hunyuanClient.getApiUrl());
        assertEquals(1_000_000, hunyuanClient.maxContextWindow());
        assertEquals(false, hunyuanClient.supportsImageInput());
        assertEquals(true, hunyuanClient.supportsPromptCaching());
    }

    @Test
    void createsStepClientFromStepfunAliasAndCustomBaseUrl() {
        SimpleCliConfig config = new SimpleCliConfig();
        config.setProviders(new LinkedHashMap<>());
        config.getProviders().put("step",
                new SimpleCliConfig.ProviderConfig(
                        "test-step-key",
                        "https://api.stepfun.com/step_plan/v1",
                        "step-router-v1"));

        LlmClient client = LlmClientFactory.create("stepfun", config);

        StepClient stepClient = assertInstanceOf(StepClient.class, client);
        assertEquals("step-router-v1", stepClient.getModelName());
        assertEquals("https://api.stepfun.com/step_plan/v1/chat/completions", stepClient.getApiUrl());
    }

    @Test
    void createsKimiClientFromMoonshotAliasAndCustomBaseUrl() {
        SimpleCliConfig config = new SimpleCliConfig();
        config.setProviders(new LinkedHashMap<>());
        config.getProviders().put("kimi",
                new SimpleCliConfig.ProviderConfig(
                        "test-kimi-key",
                        "https://api.moonshot.ai/v1",
                        "kimi-k2.6"));

        LlmClient client = LlmClientFactory.create("moonshot", config);

        KimiClient kimiClient = assertInstanceOf(KimiClient.class, client);
        assertEquals("kimi", kimiClient.getProviderName());
        assertEquals("kimi-k2.6", kimiClient.getModelName());
        assertEquals(256_000, kimiClient.maxContextWindow());
    }

    @Test
    void createsFreeLlmApiClientFromConfiguredProvider() {
        SimpleCliConfig config = new SimpleCliConfig();
        config.setProviders(new LinkedHashMap<>());
        config.getProviders().put("freellmapi",
                new SimpleCliConfig.ProviderConfig(
                        "test-free-key",
                        "http://localhost:5173/v1",
                        "auto"));

        LlmClient client = LlmClientFactory.create("free-llm-api", config);

        FreeLlmApiClient freeClient = assertInstanceOf(FreeLlmApiClient.class, client);
        assertEquals("freellmapi", freeClient.getProviderName());
        assertEquals("auto", freeClient.getModelName());
        assertEquals("http://localhost:5173/v1/chat/completions", freeClient.getApiUrl());
        assertEquals(128_000, freeClient.maxContextWindow());
    }

    @Test
    void createsXfyunMaaSClientFromAliasAndConfiguredProvider() {
        SimpleCliConfig config = new SimpleCliConfig();
        config.setProviders(new LinkedHashMap<>());
        config.getProviders().put("xfyun",
                new SimpleCliConfig.ProviderConfig(
                        "test-xfyun-key",
                        "https://maas-api.cn-huabei-1.xf-yun.com/v2",
                        "Qwen3.6-35B-A3B"));
        config.getProviders().get("xfyun").setLoraId("0");

        LlmClient client = LlmClientFactory.create("maas", config);

        XfyunMaaSClient xfyunClient = assertInstanceOf(XfyunMaaSClient.class, client);
        assertEquals("xfyun", xfyunClient.getProviderName());
        assertEquals("Qwen3.6-35B-A3B", xfyunClient.getModelName());
        assertEquals("https://maas-api.cn-huabei-1.xf-yun.com/v2/chat/completions", xfyunClient.getApiUrl());
        assertEquals(128_000, xfyunClient.maxContextWindow());
        assertEquals(false, xfyunClient.supportsTools());
    }

    @Test
    void createsAgnesClientFromAliasAndConfiguredProvider() {
        SimpleCliConfig config = new SimpleCliConfig();
        config.setProviders(new LinkedHashMap<>());
        config.getProviders().put("agnes",
                new SimpleCliConfig.ProviderConfig(
                        "test-agnes-key",
                        "https://apihub.agnes-ai.com/v1",
                        "agnes-2.0-flash"));

        LlmClient client = LlmClientFactory.create("agnes-ai", config);

        AgnesClient agnesClient = assertInstanceOf(AgnesClient.class, client);
        assertEquals("agnes", agnesClient.getProviderName());
        assertEquals("agnes-2.0-flash", agnesClient.getModelName());
        assertEquals("https://apihub.agnes-ai.com/v1/chat/completions", agnesClient.getApiUrl());
        assertEquals(1_000_000, agnesClient.maxContextWindow());
    }

    @Test
    void returnsNullForUnknownProvider() {
        SimpleCliConfig config = new SimpleCliConfig();
        config.getProviders().put("unknown", new SimpleCliConfig.ProviderConfig("test-key", null, "unknown-model"));

        assertNull(LlmClientFactory.create("unknown", config));
    }

    private static String expectedStepChatUrl(String baseUrl) {
        String normalized = baseUrl != null && !baseUrl.isBlank()
                ? baseUrl.trim()
                : "https://api.stepfun.com/v1";
        String withoutTrailingSlash = normalized.replaceAll("/+$", "");
        if (withoutTrailingSlash.endsWith("/chat/completions")) {
            return withoutTrailingSlash;
        }
        return withoutTrailingSlash + "/chat/completions";
    }
}
