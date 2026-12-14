package com.simplecli.agent;

import java.util.regex.Pattern;

/** Optional ReAct guidance for requests that explicitly ask for new or updated tests. */
final class TestReviewPrompt {
    static final String PROPERTY = "simplecli.react.test-review";
    static final String HEADING = "测试交付复核";

    private static final Pattern CHINESE = Pattern.compile(
            "^(?:请\\s*)?(?:(?:帮我|帮忙|给我)\\s*)?(?:(?:给(?!我)|为)[^，。！？；\\r\\n]{0,60}?)?"
                    + "(?:补(?:写|充|齐)?|编写|撰写|写|新增|添加|增加|生成|修改)"
                    + "[^，。！？；\\r\\n]{0,35}?(?:测试|用例)");
    private static final Pattern ENGLISH = Pattern.compile(
            "(?i)^(?:please\\s+)?(?:add|write|create|generate|implement|extend|update)\\s+"
                    + "(?:(?:a|an|some|the|more|missing|new|additional|JUnit(?:\\s+5)?|unit|integration|"
                    + "regression|e2e|automated|end-to-end)\\s+)*(?:tests|test\\s+(?:cases?|suite|coverage))\\b");
    private static final String GUIDANCE = HEADING + "\n\n"
            + "交付测试前检查涉及写入或更新的失败路径。按被测功能的实际行为，考虑目标记录不存在"
            + "与已存在时是否应分别测试。已有数据的场景先准备原记录，再触发失败，并检查关键记录和"
            + "相关计数是否按预期保留。沿用用户指定的测试范围和验证命令。";

    private TestReviewPrompt() {}

    static boolean appliesTo(String submittedUserInput) {
        if (!Boolean.getBoolean(PROPERTY) || submittedUserInput == null) {
            return false;
        }
        String input = submittedUserInput.stripLeading();
        return CHINESE.matcher(input).find() || ENGLISH.matcher(input).find();
    }

    static String appendTo(String taskContext) {
        return taskContext.isBlank() ? GUIDANCE : taskContext + "\n\n" + GUIDANCE;
    }
}
