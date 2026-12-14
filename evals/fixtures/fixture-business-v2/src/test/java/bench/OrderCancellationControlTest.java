package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OrderCancellationControlTest {
    @Test void publicWorkflow() {
        var s = new OrderCancellation();
        assertTrue(s.cancel(15));
        assertEquals("CANCELLED",s.state());
    }
}
