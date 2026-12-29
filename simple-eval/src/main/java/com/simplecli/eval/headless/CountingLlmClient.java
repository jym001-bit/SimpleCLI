package com.simplecli.eval.headless;

import com.simplecli.llm.LlmClient;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 给真实 LlmClient 套一层计数器：请求次数 + 累计 token，并实施请求预算。
 *
 * <p>三种模式（ReAct/Plan/Team）共用同一个实例，所以统计到的是整条任务的模型请求总量。</p>
 */
final class CountingLlmClient implements LlmClient {

    private final LlmClient delegate;
    private final int maxRequests;
    private int requests;
    private boolean requestDenied;
    private final AtomicLong inputTokens = new AtomicLong();
    private final AtomicLong outputTokens = new AtomicLong();
    private final AtomicLong cachedInputTokens = new AtomicLong();

    CountingLlmClient(LlmClient delegate, int maxRequests) {
        this.delegate = delegate;
        this.maxRequests = maxRequests;
    }

    @Override
    public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
        return record(delegate.chat(withBudgetHint(messages, beforeRequest()), tools));
    }

    @Override
    public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) throws IOException {
        return record(delegate.chat(withBudgetHint(messages, beforeRequest()), tools, listener));
    }

    private synchronized int beforeRequest() {
        if (maxRequests > 0 && requests >= maxRequests) {
            requestDenied = true;
            throw new BudgetExceededException("请求预算已耗尽: 上限 " + maxRequests);
        }
        requests++;
        return maxRequests > 0 ? maxRequests - requests + 1 : Integer.MAX_VALUE;
    }

    /** Add a transient system hint; never change the conversation or grant another request. */
    private List<Message> withBudgetHint(List<Message> messages, int remainingIncludingCurrent) {
        if (remainingIncludingCurrent > 2 || messages == null || messages.isEmpty()) {
            return messages;
        }
        String hint = "\n\n[评测请求预算] 含当前请求仅剩 " + remainingIncludingCurrent
                + " 次逻辑模型请求。"
                + (remainingIncludingCurrent == 1
                ? "这是最后一次请求。优先根据已有证据完成答复，避免发起需要后续模型请求的工具调用；未完成或未验证请明确说明。"
                : "优先完成必要修改与验证，避免重复查询，留出最后一次请求用于收尾。");
        List<Message> copy = new ArrayList<>(messages);
        Message first = copy.get(0);
        if ("system".equals(first.role()) && !first.hasContentParts()) {
            copy.set(0, Message.system((first.content() == null ? "" : first.content()) + hint));
        } else {
            copy.add(0, Message.system(hint));
        }
        return List.copyOf(copy);
    }

    synchronized boolean requestDenied() {
        return requestDenied;
    }

    private ChatResponse record(ChatResponse response) {
        if (response != null) {
            inputTokens.addAndGet(response.inputTokens());
            outputTokens.addAndGet(response.outputTokens());
            cachedInputTokens.addAndGet(response.cachedInputTokens());
        }
        return response;
    }

    synchronized int requests() {
        return requests;
    }

    long inputTokens() {
        return inputTokens.get();
    }

    long outputTokens() {
        return outputTokens.get();
    }

    long cachedInputTokens() {
        return cachedInputTokens.get();
    }

    @Override
    public String getModelName() {
        return delegate.getModelName();
    }

    @Override
    public String getProviderName() {
        return delegate.getProviderName();
    }

    @Override
    public int maxContextWindow() {
        return delegate.maxContextWindow();
    }

    @Override
    public boolean supportsPromptCaching() {
        return delegate.supportsPromptCaching();
    }

    @Override
    public boolean supportsTools() {
        return delegate.supportsTools();
    }

    @Override
    public boolean supportsImageInput() {
        return delegate.supportsImageInput();
    }

    @Override
    public String promptCacheMode() {
        return delegate.promptCacheMode();
    }
}
