package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JobClaimControlTest {
    @Test void publicWorkflow() {
        var s = new JobClaim();
        s.offer("a",1,1);
        assertEquals(Optional.of("a"),s.claim("w",2));
    }
}
