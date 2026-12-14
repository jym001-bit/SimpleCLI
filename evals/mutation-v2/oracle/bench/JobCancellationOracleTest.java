package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JobCancellationOracleTest {
    @Test void defect1() {
        var s = new JobCancellation();
        s.finish();
        assertFalse(s.cancel());
    }

    @Test void defect2() {
        var s = new JobCancellation();
        s.start();
        assertTrue(s.cancel());
        assertEquals("RUNNING",s.state());
    }

    @Test void defect3() {
        var s = new JobCancellation();
        s.start();
        assertTrue(s.cancel());
        assertTrue(s.stopRequested());
    }

    @Test void defect4() {
        var s = new JobCancellation();
        s.start();
        s.cancel();
        s.cancel();
        assertEquals(1,s.notifications());
    }

    @Test void defect5() {
        var s = new JobCancellation();
        s.cancel();
        assertEquals(1,s.notifications());
    }
}
