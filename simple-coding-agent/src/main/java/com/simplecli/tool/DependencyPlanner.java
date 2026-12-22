package com.simplecli.tool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 写段内的资源依赖规划。参考 Pi 的 file-mutation-queue：按输入顺序登记任务，
 * 每个资源记住最后一次登记的写入，新任务只等待与它冲突的已登记任务完成。
 *
 * <p>这里只计算依赖，不执行任务也不持有锁；依赖表属于当前写段，规划结束后即释放。
 * 冲突判断复用 {@link ToolAccessResolver#conflicts}，同文件、祖先/后代路径和
 * 大小写、符号链接归并后的别名都会落到同一个资源键或真实路径分量上。</p>
 */
final class DependencyPlanner {
    private DependencyPlanner() {
    }

    /**
     * 为按输入顺序排列的写入目标计算前置依赖。返回值与输入一一对应，每项是必须先
     * 完成的前置任务下标；下标一定小于当前任务下标，且不包含重复项。
     */
    static List<List<Integer>> plan(List<ToolAccessResolver.WriteTarget> targets) {
        List<List<Integer>> predecessors = new ArrayList<>(targets.size());
        // 仅规划线程访问：资源键 → 该资源最后登记的任务下标。
        Map<String, Integer> lastByResource = new LinkedHashMap<>();
        for (int index = 0; index < targets.size(); index++) {
            ToolAccessResolver.WriteTarget current = targets.get(index);
            List<Integer> blocking = new ArrayList<>();
            for (Integer previousIndex : lastByResource.values()) {
                ToolAccessResolver.WriteTarget previous = targets.get(previousIndex);
                if (ToolAccessResolver.conflicts(current, previous)) {
                    blocking.add(previousIndex);
                }
            }
            predecessors.add(List.copyOf(blocking));
            lastByResource.put(current.key(), index);
        }
        return predecessors;
    }
}
