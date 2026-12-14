package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConfigBatchControlTest {
    @Test void publicWorkflow() {
        var s = new ConfigBatch();
        assertTrue(s.apply(Map.of("a",5),0));
        assertEquals(5,s.get("a"));
    }
}
