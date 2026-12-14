package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JobSubmissionControlTest {
    @Test void publicWorkflow() {
        var s = new JobSubmission();
        assertTrue(s.submit("a","one"));
        assertEquals(1,s.size());
    }
}
