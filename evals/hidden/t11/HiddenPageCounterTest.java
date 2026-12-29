package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HiddenPageCounterTest {
    @Test void behavior() {
        assertEquals(3, PageCounter.pages(21,10)); assertEquals(0, PageCounter.pages(0,10)); assertEquals(2, PageCounter.pages(Integer.MAX_VALUE,Integer.MAX_VALUE-1)); assertThrows(IllegalArgumentException.class, () -> PageCounter.pages(3,0));
    }
}
