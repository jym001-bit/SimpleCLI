package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HiddenRetryDelayTest {
    @Test void behavior() {
        assertEquals(8, RetryDelay.delay(2,2,10)); assertEquals(10, RetryDelay.delay(Integer.MAX_VALUE,2,10)); assertThrows(IllegalArgumentException.class, () -> RetryDelay.delay(-1,2,10));
    }
}
