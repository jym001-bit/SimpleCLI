package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PageCounterTest {
    @Test void behavior() {
        assertEquals(2, PageCounter.pages(20,10));
    }
}
