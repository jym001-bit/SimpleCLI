package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HiddenStockReservationTest {
    @Test void behavior() {
        assertThrows(IllegalArgumentException.class, () -> StockReservation.remaining(1,2)); assertEquals(0, StockReservation.remaining(5,5)); assertThrows(IllegalArgumentException.class, () -> StockReservation.remaining(5,-1));
    }
}
