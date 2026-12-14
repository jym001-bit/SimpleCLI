package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JobCompletionControlTest {
    @Test void publicWorkflow() {
        var s = new JobCompletion();
        assertTrue(s.finish("w",10,"ok"));
        assertEquals(1,s.accepted());
    }
}
