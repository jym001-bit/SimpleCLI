package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OrderShipmentOracleTest {
    @Test void defect1() {
        var s = new OrderShipment();
        assertFalse(s.ship(Map.of()));
    }

    @Test void defect2() {
        var s = new OrderShipment();
        s.put("A",2);
        assertFalse(s.ship(Map.of("A",0)));
    }

    @Test void defect3() {
        var s = new OrderShipment();
        s.put("A",3);
        assertFalse(s.ship(Map.of("A",1,"B",1)));
        assertEquals(3,s.left("A"));
    }

    @Test void defect4() {
        var s = new OrderShipment();
        s.put("A",5);
        s.ship(Map.of("A",2));
        s.ship(Map.of("A",1));
        assertEquals(Map.of("A",3),s.sent());
    }

    @Test void defect5() {
        var s = new OrderShipment();
        s.put("A",2);
        s.put("B",2);
        s.ship(Map.of("A",2));
        assertFalse(s.complete());
    }
}
