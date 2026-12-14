package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StockReceiptOracleTest {
    @Test void defect1() {
        var s = new StockReceipt();
        assertFalse(s.receive("  ","A",2));
    }

    @Test void defect2() {
        var s = new StockReceipt();
        assertFalse(s.receive("x","  ",2));
    }

    @Test void defect3() {
        var s = new StockReceipt();
        s.receive("x","A",2);
        s.receive("x","A",2);
        assertEquals(2,s.quantity("A"));
    }

    @Test void defect4() {
        var s = new StockReceipt();
        s.receive("x","A",2);
        s.receive("y","A",3);
        assertEquals(5,s.quantity("A"));
    }

    @Test void defect5() {
        var s = new StockReceipt();
        s.receive("x","A",Integer.MAX_VALUE);
        assertFalse(s.receive("y","A",1));
        assertFalse(s.received("y"));
    }
}
