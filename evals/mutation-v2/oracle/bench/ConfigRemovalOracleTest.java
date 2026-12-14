package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConfigRemovalOracleTest {
    @Test void defect1() {
        var s = new ConfigRemoval();
        assertFalse(s.remove("x",0));
    }

    @Test void defect2() {
        var s = new ConfigRemoval();
        s.seed("x","on",2,true);
        assertFalse(s.remove("x",2));
        assertNotNull(s.get("x"));
    }

    @Test void defect3() {
        var s = new ConfigRemoval();
        s.seed("x","on",2,false);
        assertFalse(s.remove("x",1));
        assertNotNull(s.get("x"));
    }

    @Test void defect4() {
        var s = new ConfigRemoval();
        s.seed("x","on",2,false);
        s.remove("x",2);
        assertEquals(List.of("x"),s.audit());
    }

    @Test void defect5() {
        var s = new ConfigRemoval();
        s.seed("x","on",2,false);
        s.seed("y","on",3,false);
        s.remove("x",2);
        s.remove("y",3);
        assertEquals(List.of("x","y"),s.audit());
    }
}
