package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OrderCompletionOracleTest {
    @Test void defect1() {
        var s = new OrderCompletion();
        assertFalse(s.receive("eve",3));
    }

    @Test void defect2() {
        var s = new OrderCompletion();
        assertFalse(s.receive("alice",-1));
    }

    @Test void defect3() {
        var s = new OrderCompletion();
        s.waiting();
        assertFalse(s.receive("alice",3));
        assertEquals("PAID",s.state());
    }

    @Test void defect4() {
        var s = new OrderCompletion();
        s.voidOrder();
        assertFalse(s.receive("alice",3));
    }

    @Test void defect5() {
        var s = new OrderCompletion();
        s.receive("alice",3);
        assertTrue(s.receive("alice",6));
        assertEquals(3,s.receivedAt());
        assertEquals(1,s.events());
    }
}
