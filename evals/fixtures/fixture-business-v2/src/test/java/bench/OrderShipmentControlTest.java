package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OrderShipmentControlTest {
    @Test void publicWorkflow() {
        var s = new OrderShipment();
        s.put("A",5);
        assertTrue(s.ship(Map.of("A",2)));
        assertEquals(3,s.left("A"));
    }
}
