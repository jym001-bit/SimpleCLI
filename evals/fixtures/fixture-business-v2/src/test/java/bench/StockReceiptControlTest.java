package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StockReceiptControlTest {
    @Test void publicWorkflow() {
        var s = new StockReceipt();
        assertTrue(s.receive("x","A",5));
        assertEquals(5,s.quantity("A"));
    }
}
