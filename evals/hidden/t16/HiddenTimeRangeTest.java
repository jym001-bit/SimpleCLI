package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HiddenTimeRangeTest {
    @Test void behavior() {
        assertFalse(TimeRange.overlaps(1,3,3,5)); assertTrue(TimeRange.overlaps(1,9,3,4)); assertThrows(IllegalArgumentException.class, () -> TimeRange.overlaps(2,2,1,3));
    }
}
