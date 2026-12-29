package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TimeRangeTest {
    @Test void behavior() {
        assertTrue(TimeRange.overlaps(1,4,3,5));
    }
}
