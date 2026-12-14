package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OrderRefundControlTest {
    @Test void publicWorkflow() {
        var s = new OrderRefund();
        assertTrue(s.refund("r",20));
        assertEquals(20,s.total());
    }
}
