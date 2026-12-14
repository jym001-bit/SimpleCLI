package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JobCancellationControlTest {
    @Test void publicWorkflow() {
        var s = new JobCancellation();
        assertTrue(s.cancel());
        assertEquals("CANCELLED",s.state());
    }
}
