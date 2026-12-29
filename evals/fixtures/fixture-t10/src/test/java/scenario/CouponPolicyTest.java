package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CouponPolicyTest {
    @Test void behavior() {
        assertEquals(20, CouponPolicy.discount(100,20));
    }
}
