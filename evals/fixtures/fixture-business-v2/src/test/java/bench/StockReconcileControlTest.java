package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StockReconcileControlTest {
    @Test void publicWorkflow() {
        var s = new StockReconcile();
        s.put("A",4,1);
        assertTrue(s.reconcile("A",3,1));
        assertEquals(new StockReconcile.Stock(3,2),s.get("A"));
    }
}
