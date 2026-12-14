package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OrderConfirmationOracleTest {
    @Test void defect1() {
        var s = new OrderConfirmation();
        assertFalse(s.confirm("tx",99));
        assertEquals("OPEN",s.state());
    }

    @Test void defect2() {
        var s = new OrderConfirmation();
        assertFalse(s.confirm("  ",100));
    }

    @Test void defect3() {
        var s = new OrderConfirmation();
        s.expire();
        assertFalse(s.confirm("tx",100));
        assertEquals("EXPIRED",s.state());
    }

    @Test void defect4() {
        var s = new OrderConfirmation();
        s.confirm("tx",100);
        assertFalse(s.confirm("other",100));
        assertEquals("tx",s.reference());
    }

    @Test void defect5() {
        var s = new OrderConfirmation();
        s.confirm("tx",100);
        assertTrue(s.confirm("tx",100));
        assertEquals(100,s.settled());
    }
}
