package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConfigRemovalControlTest {
    @Test void publicWorkflow() {
        var s = new ConfigRemoval();
        s.seed("x","on",2,false);
        assertTrue(s.remove("x",2));
        assertNull(s.get("x"));
    }
}
