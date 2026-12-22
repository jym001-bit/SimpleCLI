package com.simplecli.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.simplecli.core.ToolInvocation;
import com.simplecli.policy.PathGuard;
import java.nio.file.Path;
import java.util.Set;

/**
 * 调度器的资源识别器：判定一个内置 write_file / edit_file 调用能否进入并行写段，
 * 并用与 {@link WriteCoordinator} 完全相同的规范化规则计算资源键。
 *
 * <p>判定保守：名字不在白名单、审批层不确定（{@code isDefinitelyApprovalFree=false}）、
 * 参数里拿不到 path、路径越界或解析失败，一律不进入写段，退回串行路径保留原有的
 * 审批、校验与错误语义。准备阶段只做路径计算（resolveSafe 不创建任何东西），
 * 真正的执行期安全校验仍在原有执行路径里原样发生。</p>
 */
final class ToolAccessResolver {
    /** 允许进入并行写段的内置工具；不进 PARALLEL_SAFE_TOOLS（它们有副作用）。 */
    static final Set<String> BATCH_WRITABLE_TOOLS = Set.of("write_file", "edit_file");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ToolRegistry registry;

    ToolAccessResolver(ToolRegistry registry) {
        this.registry = registry;
    }

    /**
     * 解析写调用的目标资源；返回 null 表示不能进入并行写段（原因由串行路径如实给出）。
     * 资源键复用 WriteCoordinator 的锁键规则：绝对路径、统一分隔符、dos 视图统一小写，
     * 因此相对路径、大小写变体、符号链接（resolveSafe 已做 toRealPath）与不存在的目标
     * 都会归并到同一个键。
     */
    WriteTarget resolve(ToolInvocation invocation) {
        String name = invocation.name();
        if (name == null || !BATCH_WRITABLE_TOOLS.contains(name)) {
            return null;
        }
        String argumentsJson = invocation.argumentsJson();
        if (!registry.isDefinitelyApprovalFree(name, argumentsJson)
                || registry.argumentError(name, argumentsJson) != null) {
            return null;
        }
        String path = text(argumentsJson, "path");
        if (path == null || path.isBlank()) {
            return null;
        }
        try {
            PathGuard guard = registry.pathGuard();
            Path safe = guard.resolveSafe(path);
            return new WriteTarget(safe, WriteCoordinator.normalizedLockKey(safe), guard);
        } catch (RuntimeException planningFailure) {
            // 越界、符号链接出界等：串行路径给出原有错误，调度不做任何补救
            return null;
        }
    }

    /**
     * 冲突判定：同一资源键，或已解析绝对路径上的祖先/后代关系（用 Path.startsWith 的
     * 真分量语义，不按字符串前缀）。祖先与后代保守串行，避免目录/文件身份在批次内
     * 发生变化时丢更新。
     */
    static boolean conflicts(WriteTarget a, WriteTarget b) {
        return a.key().equals(b.key())
                || a.resolvedPath().startsWith(b.resolvedPath())
                || b.resolvedPath().startsWith(a.resolvedPath());
    }

    private static String text(String json, String field) {
        try {
            JsonNode node = MAPPER.readTree(json == null || json.isBlank() ? "{}" : json);
            return node.path(field).asText(null);
        } catch (Exception parseFailure) {
            return null;
        }
    }

    /** 一个写调用的资源身份：目标绝对路径、锁键和解析时使用的工作区路径围栏。 */
    record WriteTarget(Path resolvedPath, String key, PathGuard guard) {}
}
