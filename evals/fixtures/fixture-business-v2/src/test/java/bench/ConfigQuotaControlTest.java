package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConfigQuotaControlTest {
    @Test void publicWorkflow() {
        var s = new ConfigQuota();
        assertTrue(s.change("a",20));
        assertEquals(20,s.total());
    }
}
