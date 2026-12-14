package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OrderReturnControlTest {
    @Test void publicWorkflow() {
        var s = new OrderReturn();
        s.seed("A",5);
        assertTrue(s.register("x","A",2,3));
        assertEquals(2,s.returned("A"));
    }
}
