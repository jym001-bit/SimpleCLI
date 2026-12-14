package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StockTransferControlTest {
    @Test void publicWorkflow() {
        var s = new StockTransfer();
        s.put("A",5);
        assertTrue(s.transfer("A","B",2));
        assertEquals(3,s.get("A"));
        assertEquals(2,s.get("B"));
    }
}
