package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HiddenRateWindowTest {
    @Test void behavior() {
        assertFalse(RateWindow.within(4,2,5)); assertFalse(RateWindow.within(Integer.MAX_VALUE,1,Integer.MAX_VALUE)); assertThrows(IllegalArgumentException.class, () -> RateWindow.within(-1,1,2));
    }
}
