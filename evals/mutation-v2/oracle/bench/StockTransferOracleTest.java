package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StockTransferOracleTest {
    @Test void defect1() {
        var s = new StockTransfer();
        s.put("A",5);
        assertFalse(s.transfer("A","A",2));
        assertEquals(5,s.get("A"));
    }

    @Test void defect2() {
        var s = new StockTransfer();
        s.put("A",3);
        assertTrue(s.transfer("A","B",3));
    }

    @Test void defect3() {
        var s = new StockTransfer();
        s.put("A",5);
        s.put("B",3);
        s.transfer("A","B",2);
        assertEquals(5,s.get("B"));
    }

    @Test void defect4() {
        var s = new StockTransfer();
        s.put("A",5);
        s.put("B",Integer.MAX_VALUE);
        assertFalse(s.transfer("A","B",1));
    }

    @Test void defect5() {
        var s = new StockTransfer();
        s.put("A",2);
        assertFalse(s.transfer("A","B",4));
        assertEquals(2,s.get("A"));
    }
}
