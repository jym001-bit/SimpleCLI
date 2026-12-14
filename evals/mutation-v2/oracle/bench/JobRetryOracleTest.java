package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JobRetryOracleTest {
    @Test void defect1() {
        var s = new JobRetry();
        s.running();
        assertFalse(s.retry(11));
    }

    @Test void defect2() {
        var s = new JobRetry();
        s.seed(3,10);
        assertFalse(s.retry(11));
        assertEquals(3,s.tries());
    }

    @Test void defect3() {
        var s = new JobRetry();
        assertTrue(s.retry(10));
    }

    @Test void defect4() {
        var s = new JobRetry();
        s.seed(1,10);
        s.retry(12);
        assertEquals(2,s.tries());
    }

    @Test void defect5() {
        var s = new JobRetry();
        s.retry(11);
        assertNull(s.error());
    }
}
