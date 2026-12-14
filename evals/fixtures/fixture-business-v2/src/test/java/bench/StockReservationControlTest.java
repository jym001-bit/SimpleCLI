package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StockReservationControlTest {
    @Test void publicWorkflow() {
        var s = new StockReservation();
        s.put("A",5);
        assertTrue(s.reserve("r","A",2));
        assertEquals(3,s.available("A"));
    }
}
