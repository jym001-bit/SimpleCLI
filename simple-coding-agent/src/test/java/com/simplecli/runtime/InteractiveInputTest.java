package com.simplecli.runtime;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class InteractiveInputTest {
    private static void submit(InteractiveInput input, String task, boolean steer, String line) {
        line.codePoints().forEach(c -> input.accept(c, task, steer));
        input.accept(13, task, steer);
        input.accept(10, task, steer);
    }

    @Test void ordinaryInputAndExplicitNextRemainInOrder() {
        InteractiveInput input = new InteractiveInput();
        submit(input, "a", true, "first");
        submit(input, "a", true, "/steer 补充测试");
        submit(input, "a", true, "/next second");
        assertEquals(List.of("补充测试"), input.drainSteering("a"));
        assertEquals("first", input.next());
        assertEquals("second", input.next());
        assertNull(input.next());
    }

    @Test void unconsumedSteeringSurvivesCancellationAndModeFallback() {
        InteractiveInput input = new InteractiveInput();
        submit(input, "a", true, "/steer first");
        submit(input, "b", false, "/steer second");
        assertTrue(input.drainSteering("b").isEmpty());
        assertEquals("first", input.next());
        assertEquals("second", input.next());
    }

    @Test void steeringObserverRunsOnlyWhenExecutionDrainsTheMessage() {
        InteractiveInput input = new InteractiveInput();
        java.util.ArrayList<String> observed = new java.util.ArrayList<>();
        try (RootTaskScope root = new RootTaskScope()) {
            root.attachInteractiveInput(input);
            root.setSteeringObserver(observed::add);
            root.enableSteering();
            submit(input, root.taskId(), true, "/steer update");
            assertTrue(observed.isEmpty());
            assertEquals(List.of("update"), root.drainSteering());
            assertEquals(List.of("update"), observed);
            root.token().cancel();
            submit(input, root.taskId(), true, "/steer after cancellation");
            assertTrue(root.drainSteering().isEmpty());
            assertEquals("after cancellation", input.next());
        }
    }

    @Test void draftIsPreservedAndSupportsBackspaceAndPaste() {
        InteractiveInput input = new InteractiveInput();
        input.accept('x', "a", true);
        input.accept(127, "a", true);
        input.paste("待补充\n第二行");
        assertEquals("待补充\n第二行", input.takeDraft());
        assertNull(input.next());
    }
}
