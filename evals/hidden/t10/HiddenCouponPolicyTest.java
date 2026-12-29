package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HiddenCouponPolicyTest {
    @Test void behavior() {
        assertEquals(0, CouponPolicy.discount(0,100)); assertEquals(2147483647, CouponPolicy.discount(Integer.MAX_VALUE,100)); assertThrows(IllegalArgumentException.class, () -> CouponPolicy.discount(10,101));
    }
}
