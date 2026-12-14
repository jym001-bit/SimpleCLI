package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OrderCompletionControlTest {
    @Test void publicWorkflow() {
        var s = new OrderCompletion();
        assertTrue(s.receive("alice",3));
        assertEquals("COMPLETE",s.state());
    }
}
