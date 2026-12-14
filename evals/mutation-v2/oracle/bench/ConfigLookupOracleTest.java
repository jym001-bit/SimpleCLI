package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConfigLookupOracleTest {
    @Test void defect1() {
        var s = new ConfigLookup();
        s.putGlobal("mode","on");
        s.putLocal("test","mode","off");
        assertEquals("off",s.resolve("test","mode","fallback"));
    }

    @Test void defect2() {
        var s = new ConfigLookup();
        s.putGlobal("mode","on");
        s.putLocal("test","mode",null);
        assertNull(s.resolve("test","mode","fallback"));
    }

    @Test void defect3() {
        var s = new ConfigLookup();
        s.putLocal("test","mode","");
        assertEquals("",s.resolve("test","mode","fallback"));
    }

    @Test void defect4() {
        var s = new ConfigLookup();
        assertEquals("other",s.resolve("test","missing","other"));
    }

    @Test void defect5() {
        var s = new ConfigLookup();
        s.putLocal("QA","mode","high");
        assertEquals("high",s.resolve("QA","mode","fallback"));
    }
}
