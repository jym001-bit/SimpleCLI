package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConfigLookupControlTest {
    @Test void publicWorkflow() {
        var s = new ConfigLookup();
        s.putGlobal("mode","on");
        assertEquals("on",s.resolve("test","mode","off"));
    }
}
