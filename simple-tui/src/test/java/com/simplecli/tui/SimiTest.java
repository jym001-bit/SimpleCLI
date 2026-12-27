package com.simplecli.tui;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SimiTest {
    @Test
    void animationsKeepTheirFootprintAndHaveDistinctFrames() {
        for (Simi.Pose pose : Simi.Pose.values()) {
            var frames = new HashSet<List<String>>();
            for (int i = 0; i < 12; i++) {
                List<String> rows = Simi.lines(pose, i);
                assertEquals(6, rows.size());
                for (String row : rows) assertEquals(18, TerminalTable.width(row));
                frames.add(rows);
            }
            if (pose != Simi.Pose.IDLE) assertTrue(frames.size() > 1, pose.name());
        }
    }
}
