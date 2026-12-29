package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StockReservationTest {
    @Test void behavior() {
        assertEquals(3, StockReservation.remaining(5,2));
    }
}
