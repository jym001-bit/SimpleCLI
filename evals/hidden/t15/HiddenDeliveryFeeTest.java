package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HiddenDeliveryFeeTest {
    @Test void behavior() {
        assertEquals(0, DeliveryFee.fee(100)); assertEquals(0, DeliveryFee.fee(101)); assertThrows(IllegalArgumentException.class, () -> DeliveryFee.fee(-1));
    }
}
