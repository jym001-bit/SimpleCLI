package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StockReconcileOracleTest {
    @Test void defect1() {
        var s = new StockReconcile();
        s.put("A",4,1);
        assertFalse(s.reconcile("A",-1,1));
    }

    @Test void defect2() {
        var s = new StockReconcile();
        s.put("A",4,1);
        assertTrue(s.reconcile("A",10000,1));
    }

    @Test void defect3() {
        var s = new StockReconcile();
        s.put("A",4,2);
        assertFalse(s.reconcile("A",3,1));
        assertEquals(new StockReconcile.Stock(4,2),s.get("A"));
    }

    @Test void defect4() {
        var s = new StockReconcile();
        s.put("A",4,1);
        assertTrue(s.reconcile("A",4,1));
        assertEquals(1,s.get("A").revision());
    }

    @Test void defect5() {
        var s = new StockReconcile();
        s.put("A",4,1);
        assertTrue(s.reconcile("A",0,1));
        assertEquals(new StockReconcile.Stock(0,2),s.get("A"));
    }
}
