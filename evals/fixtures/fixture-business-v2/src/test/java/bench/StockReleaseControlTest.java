package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StockReleaseControlTest {
    @Test void publicWorkflow() {
        var s = new StockRelease();
        s.put("r",4);
        assertTrue(s.release("r",2));
        assertEquals(2,s.available());
    }
}
