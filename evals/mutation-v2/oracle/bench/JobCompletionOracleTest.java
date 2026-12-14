package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JobCompletionOracleTest {
    @Test void defect1() {
        var s = new JobCompletion();
        assertFalse(s.finish("other",10,"ok"));
        assertNull(s.completedAt());
    }

    @Test void defect2() {
        var s = new JobCompletion();
        assertTrue(s.finish("w",20,"ok"));
    }

    @Test void defect3() {
        var s = new JobCompletion();
        s.finish("w",10,"ok");
        assertFalse(s.finish("w",11,"bad"));
        assertEquals("ok",s.stored());
    }

    @Test void defect4() {
        var s = new JobCompletion();
        s.finish("w",10,"ok");
        assertTrue(s.finish("w",11,"ok"));
        assertEquals(10,s.completedAt());
    }

    @Test void defect5() {
        var s = new JobCompletion();
        assertTrue(s.finish("w",10,""));
        assertEquals("",s.stored());
    }
}
