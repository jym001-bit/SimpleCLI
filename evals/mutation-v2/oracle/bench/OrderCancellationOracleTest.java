package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OrderCancellationOracleTest {
    @Test void defect1() {
        var s = new OrderCancellation();
        s.ship();
        assertFalse(s.cancel(15));
        assertEquals("SHIPPED",s.state());
    }

    @Test void defect2() {
        var s = new OrderCancellation();
        assertFalse(s.cancel(9));
    }

    @Test void defect3() {
        var s = new OrderCancellation();
        assertTrue(s.cancel(40));
    }

    @Test void defect4() {
        var s = new OrderCancellation();
        s.cancel(15);
        s.cancel(16);
        assertEquals(100,s.refunded());
    }

    @Test void defect5() {
        var s = new OrderCancellation();
        assertTrue(s.cancel(15));
        assertEquals(100,s.refunded());
    }
}
