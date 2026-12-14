package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConfigUpdateOracleTest {
    @Test void defect1() {
        var s = new ConfigUpdate();
        assertFalse(s.update("a",-1,0));
    }

    @Test void defect2() {
        var s = new ConfigUpdate();
        assertTrue(s.update("a",600,0));
    }

    @Test void defect3() {
        var s = new ConfigUpdate();
        s.seed("a",30,2);
        assertFalse(s.update("a",50,1));
        assertEquals(new ConfigUpdate.Entry(30,2),s.get("a"));
    }

    @Test void defect4() {
        var s = new ConfigUpdate();
        s.seed("a",20,1);
        assertTrue(s.update("a",20,1));
        assertEquals(1,s.get("a").rev());
    }

    @Test void defect5() {
        var s = new ConfigUpdate();
        s.seed("a",20,1);
        assertFalse(s.update("a",900,1));
        assertEquals(new ConfigUpdate.Entry(20,1),s.get("a"));
    }
}
