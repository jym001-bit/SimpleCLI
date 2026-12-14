package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConfigRollbackControlTest {
    @Test void publicWorkflow() {
        var s = new ConfigRollback();
        s.set("a","one");
        assertTrue(s.checkpoint("stable"));
        assertTrue(s.restore("stable",1));
    }
}
