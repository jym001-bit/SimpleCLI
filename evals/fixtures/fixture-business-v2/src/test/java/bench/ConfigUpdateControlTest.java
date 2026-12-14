package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConfigUpdateControlTest {
    @Test void publicWorkflow() {
        var s = new ConfigUpdate();
        s.seed("a",20,1);
        assertTrue(s.update("a",30,1));
        assertEquals(new ConfigUpdate.Entry(30,2),s.get("a"));
    }
}
