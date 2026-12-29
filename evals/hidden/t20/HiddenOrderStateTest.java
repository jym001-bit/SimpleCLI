package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HiddenOrderStateTest {
    @Test void behavior() {
        assertFalse(OrderState.allowed("SHIPPED","NEW")); assertTrue(OrderState.allowed("NEW","CANCELLED")); assertTrue(OrderState.allowed("PAID","SHIPPED")); assertFalse(OrderState.allowed(null,"PAID"));
    }
}
