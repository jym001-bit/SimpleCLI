package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StockReleaseOracleTest {
    @Test void defect1() {
        var s = new StockRelease();
        s.put("r",4);
        assertFalse(s.release("r",0));
    }

    @Test void defect2() {
        var s = new StockRelease();
        s.put("r",4);
        assertTrue(s.release("r",4));
    }

    @Test void defect3() {
        var s = new StockRelease();
        s.put("r",4);
        s.release("r",4);
        assertNull(s.remaining("r"));
    }

    @Test void defect4() {
        var s = new StockRelease();
        s.put("r",4);
        s.release("r",2);
        assertEquals(2,s.remaining("r"));
    }

    @Test void defect5() {
        var s = new StockRelease();
        s.put("r",4);
        s.release("r",1);
        s.release("r",2);
        assertEquals(3,s.available());
    }
}
