package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DeliveryFeeTest {
    @Test void behavior() {
        assertEquals(8, DeliveryFee.fee(50));
    }
}
