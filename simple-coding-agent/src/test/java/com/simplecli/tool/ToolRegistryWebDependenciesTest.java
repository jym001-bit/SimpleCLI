package com.simplecli.tool;

import com.simplecli.web.NetworkPolicy;
import com.simplecli.web.SearchProvider;
import com.simplecli.web.SearchResult;
import com.simplecli.web.WebFetcher;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ToolRegistry 联网依赖的安装语义。评测拆去 simple-eval 模块后，这里不再借用它的 D4WebMock，
 * 改为自带一个可计数的离线搜索桩，断言含义不变：
 * 半安装（缺 networkPolicy）不生效、完整安装后不能重复安装、已有 provider 时离线安装被拒。
 */
class ToolRegistryWebDependenciesTest {
    @Test void partialInstallHasNoEffectAndCompleteInstallCannotBeReplaced() {
        var provider = new RecordingSearchProvider();
        var registry = new EmbeddedRegistry();
        assertThrows(NullPointerException.class, () -> registry.installWebDependencies(provider, new WebFetcher(), null));
        registry.install(provider);
        var output = registry.executeToolOutput("web_search", "{\"query\":\"current SDK defaults\",\"top_k\":2}");
        assertTrue(output.successful()); assertEquals(2, output.discoveredUrls().size());
        assertThrows(IllegalStateException.class, () -> registry.install(provider));
        assertEquals(1, provider.searches.size());
    }

    @Test void preexistingProductionOrTestProviderCannotBeReplacedByOfflineInstall() {
        var provider = new RecordingSearchProvider();
        var registry = new EmbeddedRegistry();
        registry.setSearchProvider(provider);
        assertThrows(IllegalStateException.class, () -> registry.install(provider));
        assertTrue(provider.searches.isEmpty());
    }

    private static final class EmbeddedRegistry extends ToolRegistry {
        void install(SearchProvider provider) { installWebDependencies(provider, new WebFetcher(), new NetworkPolicy()); }
    }

    /** 记录调用次数的离线搜索桩：web_search 的结果和 URL 个数由它给出，原来 mock.audit() 的断言改成数这里的请求。 */
    private static final class RecordingSearchProvider implements SearchProvider {
        final List<String> searches = new ArrayList<>();

        @Override public String name() { return "recording-stub"; }
        @Override public boolean isReady() { return true; }
        @Override public String unavailableHint() { return ""; }
        @Override public List<SearchResult> search(String query, int topK) {
            searches.add(query);
            List<SearchResult> results = List.of(
                    SearchResult.of(1, "SDK defaults", "https://example.com/sdk-defaults", "current defaults"),
                    SearchResult.of(2, "Migration notes", "https://example.com/migration", "migration notes"));
            return results.subList(0, Math.max(0, Math.min(topK, results.size())));
        }
    }
}
