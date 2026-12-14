package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StockReservationOracleTest {
    @Test void defect1() {
        var s = new StockReservation();
        s.put("A",5);
        assertFalse(s.reserve("r","A",0));
    }

    @Test void defect2() {
        var s = new StockReservation();
        s.put("A",3);
        assertTrue(s.reserve("r","A",3));
    }

    @Test void defect3() {
        var s = new StockReservation();
        s.put("A",5);
        s.reserve("r","A",2);
        assertFalse(s.reserve("r","A",3));
    }

    @Test void defect4() {
        var s = new StockReservation();
        s.put("A",5);
        s.reserve("r","A",2);
        assertTrue(s.reserve("r","A",2));
        assertEquals(3,s.available("A"));
    }

    @Test void defect5() {
        var s = new StockReservation();
        s.put("A",3);
        assertFalse(s.reserve("r","A",4));
        assertEquals(3,s.available("A"));
    }
}
