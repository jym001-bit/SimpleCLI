package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StockAllocationControlTest {
    @Test void publicWorkflow() {
        var s = new StockAllocation();
        s.add(new StockAllocation.Lot("A",1,9,5));
        assertEquals(Map.of("A",2),s.allocate(2,3));
    }
}
