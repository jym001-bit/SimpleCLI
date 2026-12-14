package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConfigRollbackOracleTest {
    @Test void defect1() {
        var s = new ConfigRollback();
        s.set("a","one");
        s.checkpoint("v");
        s.set("a","two");
        assertFalse(s.checkpoint("v"));
        s.restore("v",2);
        assertEquals("one",s.values().get("a"));
    }

    @Test void defect2() {
        var s = new ConfigRollback();
        s.set("a","one");
        s.checkpoint("v");
        s.set("a","two");
        s.restore("v",2);
        assertEquals(Map.of("a","one"),s.values());
    }

    @Test void defect3() {
        var s = new ConfigRollback();
        s.set("a","one");
        s.checkpoint("v");
        s.set("b","two");
        s.restore("v",2);
        assertEquals(Map.of("a","one"),s.values());
    }

    @Test void defect4() {
        var s = new ConfigRollback();
        s.set("a","one");
        s.checkpoint("v");
        s.set("a","two");
        assertFalse(s.restore("v",1));
        assertEquals("two",s.values().get("a"));
    }

    @Test void defect5() {
        var s = new ConfigRollback();
        s.set("a","one");
        s.checkpoint("v");
        s.restore("v",1);
        assertEquals(2,s.version());
    }
}
