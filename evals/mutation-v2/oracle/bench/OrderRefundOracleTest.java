package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OrderRefundOracleTest {
    @Test void defect1() {
        var s = new OrderRefund();
        assertFalse(s.refund("r",0));
    }

    @Test void defect2() {
        var s = new OrderRefund();
        assertTrue(s.refund("r",100));
    }

    @Test void defect3() {
        var s = new OrderRefund();
        s.refund("one",80);
        assertFalse(s.refund("two",30));
        assertEquals(80,s.total());
    }

    @Test void defect4() {
        var s = new OrderRefund();
        s.refund("r",30);
        assertFalse(s.refund("r",40));
        assertEquals(30,s.byId("r"));
    }

    @Test void defect5() {
        var s = new OrderRefund();
        s.refund("one",20);
        s.refund("two",30);
        assertEquals(50,s.total());
    }
}
