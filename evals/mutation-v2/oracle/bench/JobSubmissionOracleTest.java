package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JobSubmissionOracleTest {
    @Test void defect1() {
        var s = new JobSubmission();
        assertFalse(s.submit(" ","one"));
    }

    @Test void defect2() {
        var s = new JobSubmission();
        assertFalse(s.submit("a","  "));
    }

    @Test void defect3() {
        var s = new JobSubmission();
        s.submit("a","one");
        assertFalse(s.submit("a","two"));
        assertEquals("one",s.payload("a"));
    }

    @Test void defect4() {
        var s = new JobSubmission();
        s.submit("a","one");
        s.submit("b","one");
        s.submit("c","one");
        assertFalse(s.submit("d","one"));
    }

    @Test void defect5() {
        var s = new JobSubmission();
        s.submit("a","one");
        s.submit("b","one");
        s.submit("c","one");
        assertTrue(s.submit("c","one"));
    }
}
