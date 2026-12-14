package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JobSchedulingControlTest {
    @Test void publicWorkflow() {
        var s = new JobScheduling();
        s.offer("a",1);
        assertEquals(List.of("a"),s.drain(3,2));
    }
}
