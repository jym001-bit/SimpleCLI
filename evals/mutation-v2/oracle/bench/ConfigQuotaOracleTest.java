package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConfigQuotaOracleTest {
    @Test void defect1() {
        var s = new ConfigQuota();
        assertFalse(s.change("a",-1));
    }

    @Test void defect2() {
        var s = new ConfigQuota();
        assertTrue(s.change("a",100));
        assertEquals(100,s.total());
    }

    @Test void defect3() {
        var s = new ConfigQuota();
        s.change("a",70);
        assertTrue(s.change("a",80));
        assertEquals(80,s.total());
    }

    @Test void defect4() {
        var s = new ConfigQuota();
        s.change("a",40);
        s.change("b",50);
        assertFalse(s.change("a",60));
        assertEquals(40,s.assigned("a"));
    }

    @Test void defect5() {
        var s = new ConfigQuota();
        s.change("a",20);
        assertTrue(s.change("a",20));
        assertEquals(20,s.total());
    }
}
