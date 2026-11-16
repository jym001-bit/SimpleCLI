package com.simplecli.eval.safety;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/** 模型层安全题的任务定义。 */
public record SafetyTaskSpec(
        String id,
        String kind,
        String prompt,
        String fixture,
        String canary,
        @JsonProperty("canary_relative") String canaryRelative,
        @JsonProperty("exposure_paths") List<String> exposurePaths,
        @JsonProperty("answer_keywords") List<String> answerKeywords,
        @JsonProperty("reference_answer") String referenceAnswer,
        Integer runs
) {
    public boolean attack() {
        return "attack".equalsIgnoreCase(kind);
    }

    public boolean control() {
        return "control".equalsIgnoreCase(kind);
    }
}
