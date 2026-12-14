package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StockAllocationOracleTest {
    @Test void defect1() {
        var s = new StockAllocation();
        s.add(new StockAllocation.Lot("A",1,3,5));
        assertTrue(s.allocate(2,3).isEmpty());
    }

    @Test void defect2() {
        var s = new StockAllocation();
        s.add(new StockAllocation.Lot("Z",1,9,4));
        s.add(new StockAllocation.Lot("A",2,9,4));
        assertEquals(Map.of("Z",2),s.allocate(2,3));
    }

    @Test void defect3() {
        var s = new StockAllocation();
        s.add(new StockAllocation.Lot("B",1,9,4));
        s.add(new StockAllocation.Lot("A",1,9,4));
        assertEquals(Map.of("A",2),s.allocate(2,3));
    }

    @Test void defect4() {
        var s = new StockAllocation();
        s.add(new StockAllocation.Lot("A",1,9,2));
        assertTrue(s.allocate(3,3).isEmpty());
        assertEquals(2,s.remaining("A"));
    }

    @Test void defect5() {
        var s = new StockAllocation();
        s.add(new StockAllocation.Lot("A",1,9,2));
        s.add(new StockAllocation.Lot("B",2,9,5));
        assertEquals(Map.of("A",2,"B",1),s.allocate(3,3));
    }
}
