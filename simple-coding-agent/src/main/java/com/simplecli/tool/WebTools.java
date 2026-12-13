package com.simplecli.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.simplecli.mcp.protocol.McpToolDescriptor;
import com.simplecli.web.FetchResult;
import com.simplecli.web.HtmlExtractor;
import com.simplecli.web.NetworkPolicy;
import com.simplecli.web.SearchProvider;
import com.simplecli.web.SearchProviderFactory;
import com.simplecli.web.SearchResult;
import com.simplecli.web.WebFetcher;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;

/** 搜索和网页正文提取。只有供应商的结构化搜索结果能提供后续可访问的网址。 */
final class WebTools {
    static final int DEFAULT_FETCH_MAX_CHARS = 8_000;
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final String STEP_SEARCH_SERVER = "step_search";
    private static final String STEP_SEARCH_TOOL = "mcp__" + STEP_SEARCH_SERVER + "__web_search";
    private static final String STEP_FETCH_TOOL = "mcp__" + STEP_SEARCH_SERVER + "__web_fetch";
    private SearchProvider searchProvider;
    private WebFetcher webFetcher;
    private HtmlExtractor htmlExtractor;
    private NetworkPolicy networkPolicy;
    private final Function<String, McpToolDescriptor> mcpDescriptor;
    private final BiFunction<String, String, ToolOutput> executeTool;
    private volatile boolean preferStep;

    WebTools(Function<String, McpToolDescriptor> mcpDescriptor,
             BiFunction<String, String, ToolOutput> executeTool) {
        this.mcpDescriptor = mcpDescriptor;
        this.executeTool = executeTool;
    }

    void setCurrentModel(String provider, String model) {
        preferStep = provider != null && "step".equals(provider.trim().toLowerCase(Locale.ROOT))
                && model != null && model.trim().toLowerCase(Locale.ROOT).startsWith("step-3.7-flash");
    }

    private synchronized SearchProvider searchProvider() {
        if (searchProvider == null) {
            searchProvider = SearchProviderFactory.create();
        }
        return searchProvider;
    }

    synchronized void setSearchProvider(SearchProvider searchProvider) {
        this.searchProvider = Objects.requireNonNull(searchProvider, "searchProvider");
    }

    /**
     * Trusted embedding seam for an offline transport. Install the complete set before any Web use;
     * normal CLI construction retains the production providers and network policy. Not a model tool.
     */
    synchronized void installDependencies(SearchProvider search, WebFetcher fetcher,
                                                              NetworkPolicy policy) {
        Objects.requireNonNull(search, "search");
        Objects.requireNonNull(fetcher, "fetcher");
        Objects.requireNonNull(policy, "policy");
        if (searchProvider != null || webFetcher != null || networkPolicy != null) {
            throw new IllegalStateException("Web dependencies already initialized");
        }
        searchProvider = search;
        webFetcher = fetcher;
        networkPolicy = policy;
    }

    private synchronized WebFetcher webFetcher() {
        if (webFetcher == null) {
            webFetcher = new WebFetcher();
        }
        return webFetcher;
    }

    private synchronized HtmlExtractor htmlExtractor() {
        if (htmlExtractor == null) {
            htmlExtractor = new HtmlExtractor();
        }
        return htmlExtractor;
    }

    private synchronized NetworkPolicy networkPolicy() {
        if (networkPolicy == null) {
            networkPolicy = new NetworkPolicy();
        }
        return networkPolicy;
    }

    ToolOutput search(String query, int topK) {
        if (query == null || query.isBlank()) {
            return ToolOutput.failure("搜索关键词不能为空");
        }
        McpToolDescriptor stepTool = preferStep ? mcpDescriptor.apply(STEP_SEARCH_TOOL) : null;
        if (stepTool != null) {
            ObjectNode args = mapper.createObjectNode();
            args.put("query", query.trim());
            putIfStepToolAccepts(stepTool, args, topK,
                    "top_k", "topK", "max_results", "num_results", "limit", "count");
            ToolOutput output = executeTool.apply(STEP_SEARCH_TOOL, args.toString());
            if (isUsableMcpOutput(output)) {
                // StepSearch currently returns unstructured MCP prose. Keep it
                // useful as search text, but do not mint URL authority from it.
                return ToolOutput.text(
                        "🔍 [StepSearch] " + query.trim() + "\n\n" + output.text().trim());
            }
        }
        SearchProvider provider = searchProvider();
        if (!provider.isReady()) {
            return ToolOutput.failure("⚠️ " + provider.unavailableHint());
        }
        try {
            List<SearchResult> results = provider.search(query.trim(), topK);
            List<String> discoveredUrls = results == null
                    ? List.of()
                    : results.stream()
                    .map(SearchResult::url)
                    .filter(WebTools::isHttpUrl)
                    .distinct()
                    .toList();
            return ToolOutput.discovered(
                    formatSearchResults(provider.name(), query, results), discoveredUrls);
        } catch (Exception e) {
            return ToolOutput.failure("搜索失败 (" + provider.name() + "): " + e.getMessage());
        }
    }

    private static boolean isHttpUrl(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        try {
            java.net.URI uri = java.net.URI.create(value.trim());
            return ("http".equalsIgnoreCase(uri.getScheme())
                    || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private String formatSearchResults(String providerName, String query, List<SearchResult> results) {
        if (results == null || results.isEmpty()) {
            return "🔍 [" + providerName + "] " + query + "\n\n未找到相关结果。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("🔍 [").append(providerName).append("] ").append(query).append("\n\n");
        for (SearchResult r : results) {
            sb.append(r.position()).append(". ").append(r.title()).append("\n");
            if (!r.snippet().isBlank()) {
                String snippet = r.snippet();
                if (snippet.length() > 200) {
                    snippet = snippet.substring(0, 200) + "...";
                }
                sb.append("   ").append(snippet).append("\n");
            }
            if (!r.url().isBlank()) {
                sb.append("   🔗 ").append(r.url());
                if (!r.source().isBlank()) {
                    sb.append("  (").append(r.source()).append(")");
                }
                sb.append("\n");
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    String fetch(String url, int maxChars) {
        if (url == null || url.isBlank()) {
            return "URL 不能为空";
        }
        NetworkPolicy policy = networkPolicy();
        String denyReason = policy.checkUrl(url);
        if (denyReason != null) {
            return "❌ 网络访问被拒绝: " + denyReason;
        }
        String rateReason = policy.acquire();
        if (rateReason != null) {
            return "❌ " + rateReason;
        }
        McpToolDescriptor stepTool = preferStep ? mcpDescriptor.apply(STEP_FETCH_TOOL) : null;
        if (stepTool != null) {
            ObjectNode args = mapper.createObjectNode();
            args.put("url", url.trim());
            putIfStepToolAccepts(stepTool, args, maxChars,
                    "max_chars", "maxChars", "limit", "max_length", "maxLength");
            ToolOutput output = executeTool.apply(STEP_FETCH_TOOL, args.toString());
            if (isUsableMcpOutput(output)) {
                return "🌐 [StepSearch] 抓取: " + url.trim() + "\n\n" + output.text().trim();
            }
        }

        try {
            WebFetcher.RawResponse raw = webFetcher().fetch(url.trim());
            HtmlExtractor.Extracted extracted = htmlExtractor().extract(raw.body(), raw.url());
            String markdown = extracted.markdown();
            int originalLength = markdown.length();
            boolean truncated = false;
            if (maxChars > 0 && markdown.length() > maxChars) {
                markdown = markdown.substring(0, maxChars);
                truncated = true;
            }
            FetchResult result = FetchResult.ok(raw.url(), extracted.title(), markdown, originalLength, truncated);
            return formatFetchResult(result);
        } catch (Exception e) {
            return "抓取失败: " + e.getMessage();
        }
    }

    private static void putIfStepToolAccepts(McpToolDescriptor tool, ObjectNode args, int value, String... names) {
        if (value <= 0 || names == null || names.length == 0) {
            return;
        }
        JsonNode properties = tool.inputSchema().path("properties");
        if (!properties.isObject()) {
            return;
        }
        for (String name : names) {
            if (properties.has(name)) {
                args.put(name, value);
                return;
            }
        }
    }

    private boolean isUsableMcpOutput(ToolOutput output) {
        if (output == null || !output.successful()
                || output.text() == null || output.text().isBlank()) {
            return false;
        }
        String text = output.text().trim();
        return !text.startsWith("[HITL]")
                && !text.startsWith("🛡️")
                && !text.startsWith("工具执行失败")
                && !text.startsWith("未知工具")
                && !text.startsWith("MCP 工具返回错误");
    }

    private String formatFetchResult(FetchResult result) {
        StringBuilder sb = new StringBuilder();
        sb.append("🌐 抓取: ").append(result.url()).append("\n");
        if (!result.title().isBlank()) {
            sb.append("📄 标题: ").append(result.title()).append("\n");
        }
        if (result.bodyEmpty()) {
            sb.append("\n⚠️ ").append(result.hint()).append("\n");
            return sb.toString();
        }
        sb.append("📏 正文 ").append(result.contentLength()).append(" 字符");
        if (result.truncated()) {
            sb.append("（已截断）");
        }
        sb.append("\n\n---\n\n");
        sb.append(result.markdown());
        return sb.toString();
    }
}
