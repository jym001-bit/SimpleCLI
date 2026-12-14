package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JobRetryControlTest {
    @Test void publicWorkflow() {
        var s = new JobRetry();
        assertTrue(s.retry(11));
        assertEquals("QUEUED",s.status());
    }
}
