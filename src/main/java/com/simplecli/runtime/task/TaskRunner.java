package com.simplecli.runtime.task;

import com.simplecli.agent.ExecutionOutcome;

@FunctionalInterface
public interface TaskRunner {
    ExecutionOutcome run(String prompt) throws Exception;
}
