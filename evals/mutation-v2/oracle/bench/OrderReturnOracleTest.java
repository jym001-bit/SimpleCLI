package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OrderReturnOracleTest {
    @Test void defect1() {
        var s = new OrderReturn();
        s.seed("A",5);
        assertTrue(s.register("x","A",2,14));
    }

    @Test void defect2() {
        var s = new OrderReturn();
        s.seed("A",5);
        assertFalse(s.register("x","A",2,-1));
    }

    @Test void defect3() {
        var s = new OrderReturn();
        s.seed("A",5);
        s.seed("B",5);
        s.register("x","A",2,3);
        assertFalse(s.register("x","B",2,3));
    }

    @Test void defect4() {
        var s = new OrderReturn();
        s.seed("A",3);
        s.register("x","A",2,3);
        assertFalse(s.register("y","A",2,4));
        assertEquals(2,s.returned("A"));
    }

    @Test void defect5() {
        var s = new OrderReturn();
        s.seed("A",5);
        s.register("x","A",2,3);
        assertEquals(1800,s.cents());
    }
}
