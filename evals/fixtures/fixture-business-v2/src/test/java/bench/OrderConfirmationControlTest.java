package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OrderConfirmationControlTest {
    @Test void publicWorkflow() {
        var s = new OrderConfirmation();
        assertTrue(s.confirm("tx",100));
        assertEquals("PAID",s.state());
    }
}
