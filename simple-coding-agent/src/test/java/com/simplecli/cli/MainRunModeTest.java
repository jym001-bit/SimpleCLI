package com.simplecli.cli;

import com.simplecli.cli.CliCommandParser.CommandType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MainRunModeTest {

    @Test
    void explicitCommandInThisInputWins() {
        assertEquals("team", InteractiveCliSession.resolveRunMode(CommandType.SWITCH_TEAM, true, false, true));
        assertEquals("plan", InteractiveCliSession.resolveRunMode(CommandType.SWITCH_PLAN, false, true, false));
    }

    @Test
    void pendingOneShotFlagBeatsPlanSessionMode() {
        assertEquals("team", InteractiveCliSession.resolveRunMode(CommandType.NONE, false, true, true));
        assertEquals("plan", InteractiveCliSession.resolveRunMode(CommandType.NONE, true, false, false));
    }

    @Test
    void planSessionModeOnlyTakesOverOrdinaryInput() {
        assertEquals("plan", InteractiveCliSession.resolveRunMode(CommandType.NONE, false, false, true));
        assertEquals("react", InteractiveCliSession.resolveRunMode(CommandType.NONE, false, false, false));
    }
}
