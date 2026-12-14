package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConfigBatchOracleTest {
    @Test void defect1() {
        var s = new ConfigBatch();
        assertFalse(s.apply(Map.of(),0));
        assertEquals(0,s.revision());
    }

    @Test void defect2() {
        var s = new ConfigBatch();
        s.apply(Map.of("a",5),0);
        assertFalse(s.apply(Map.of("a",7),0));
        assertEquals(5,s.get("a"));
    }

    @Test void defect3() {
        var s = new ConfigBatch();
        s.seed("a",1);
        var patch=new LinkedHashMap<String,Integer>();
        patch.put("a",2);
        patch.put("x",100);
        assertFalse(s.apply(patch,0));
        assertEquals(1,s.get("a"));
    }

    @Test void defect4() {
        var s = new ConfigBatch();
        s.seed("a",1);
        var patch=new HashMap<String,Integer>();
        patch.put("a",null);
        assertTrue(s.apply(patch,0));
        assertNull(s.get("a"));
    }

    @Test void defect5() {
        var s = new ConfigBatch();
        s.seed("keep",1);
        s.apply(Map.of("a",2),0);
        assertEquals(1,s.get("keep"));
    }
}
