package com.simplecli.llm;

import javax.net.ssl.SSLException;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 判断一次模型调用失败是否属于“上下文超出模型窗口”，供被动溢出恢复使用。
 *
 * <p>分类原则：优先看供应商返回的结构化错误码/类型（例如 {@code context_length_exceeded}），
 * 只有供应商没有给出结构化字段时才回退到受限的文本匹配。HTTP 401/403（认证）、408/429/5xx
 * （限流或瞬时故障）以及网络异常一律不判为上下文溢出，避免把普通重试或鉴权失败误当成压缩信号。</p>
 */
public final class ContextOverflowClassifier {
    /** 供应商常用的结构化错误码/类型；不区分大小写，允许出现在 JSON 的 code/type/message 中。 */
    private static final List<String> STRUCTURED_CODES = List.of(
            "context_length_exceeded",
            "context_window_exceeded",
            "max_context_length_exceeded",
            "model_context_window_exceeded",
            "prompt_too_long",
            "prompt_is_too_long",
            "input_too_long",
            "request_too_large",
            "exceeds_context_window",
            "context_length_exceeded_error"
    );

    /** 只在错误体/异常信息里出现的受限文本特征，全部小写。 */
    private static final List<String> TEXT_PATTERNS = List.of(
            "maximum context length",
            "context length exceeded",
            "context window exceeded",
            "context window is exceeded",
            "exceeds the context window",
            "exceeds the model's maximum context",
            "exceeds the maximum context",
            "prompt is too long",
            "prompt too long",
            "input is too long",
            "input too long",
            "request too large",
            "reduce the length of the messages",
            "too many tokens",
            "maximum number of tokens",
            "token limit exceeded"
    );

    private static final List<Pattern> CHINESE_PATTERNS = List.of(
            Pattern.compile("上下文(?:长度|窗口|大小)?[^。\\n]{0,24}(?:超出|超过|过长|太长|上限)"),
            Pattern.compile("(?:超出|超过)[^。\\n]{0,12}上下文(?:长度|窗口|上限)"),
            Pattern.compile("输入(?:内容)?(?:过长|太长|超出[^。\\n]{0,8}(?:长度|上限))")
    );

    /** 出现这些字样说明更像限流/鉴权/额度问题，不能按上下文溢出处理。 */
    private static final List<String> NON_OVERFLOW_MARKERS = List.of(
            "rate limit",
            "rate_limit",
            "too many requests",
            "unauthorized",
            "authentication",
            "invalid api key",
            "incorrect api key",
            "permission denied",
            "quota"
    );

    private ContextOverflowClassifier() {
    }

    /** 判断异常链中是否存在可确认的上下文溢出错误。 */
    public static boolean isContextOverflow(Throwable failure) {
        if (failure == null) {
            return false;
        }
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof LlmHttpException http) {
                int status = http.statusCode();
                if (status == 400 || status == 413 || status == 422) {
                    return matchesOverflow(http.getMessage());
                }
                // 认证、限流、超时和服务端错误明确不是上下文溢出。
                if (status == 401 || status == 403 || status == 408 || status == 429 || status >= 500) {
                    return false;
                }
            } else if (current instanceof LlmStreamingApiException streaming) {
                if (matchesOverflow(streaming.getMessage())) {
                    return true;
                }
            } else if (current instanceof LlmStreamInterruptedException) {
                return false;
            } else if (isNetworkFailure(current)) {
                return false;
            } else if (current instanceof IOException && matchesOverflow(current.getMessage())) {
                return true;
            }
        }
        return false;
    }

    /** 响应是否被输出长度上限截断（而不是上下文溢出）。 */
    public static boolean isTruncated(LlmClient.ChatResponse response) {
        return response != null && response.truncated();
    }

    private static boolean matchesOverflow(String rawMessage) {
        if (rawMessage == null || rawMessage.isBlank()) {
            return false;
        }
        String lower = rawMessage.toLowerCase(Locale.ROOT);
        for (String marker : NON_OVERFLOW_MARKERS) {
            if (lower.contains(marker)) {
                return false;
            }
        }
        for (String code : STRUCTURED_CODES) {
            if (lower.contains(code)) {
                return true;
            }
        }
        for (String pattern : TEXT_PATTERNS) {
            if (lower.contains(pattern)) {
                return true;
            }
        }
        for (Pattern pattern : CHINESE_PATTERNS) {
            if (pattern.matcher(rawMessage).find()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNetworkFailure(Throwable failure) {
        return failure instanceof SocketTimeoutException
                || failure instanceof ConnectException
                || failure instanceof UnknownHostException
                || failure instanceof EOFException
                || failure instanceof InterruptedIOException
                || failure instanceof SSLException;
    }
}
