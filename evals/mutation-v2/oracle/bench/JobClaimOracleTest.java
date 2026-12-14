package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JobClaimOracleTest {
    @Test void defect1() {
        var s = new JobClaim();
        s.offer("a",1,1);
        assertTrue(s.claim(" ",2).isEmpty());
    }

    @Test void defect2() {
        var s = new JobClaim();
        s.offer("a",1,1);
        assertEquals(Optional.of("a"),s.claim("w",1));
    }

    @Test void defect3() {
        var s = new JobClaim();
        s.offer("a",1,1);
        s.claim("w1",2);
        assertTrue(s.claim("w2",2).isEmpty());
        assertEquals("w1",s.owner("a"));
    }

    @Test void defect4() {
        var s = new JobClaim();
        s.offer("b",1,2);
        s.offer("a",1,1);
        assertEquals(Optional.of("a"),s.claim("w",2));
    }

    @Test void defect5() {
        var s = new JobClaim();
        s.offer("a",1,1);
        s.claim("w",2);
        assertEquals("w",s.owner("a"));
    }
}
