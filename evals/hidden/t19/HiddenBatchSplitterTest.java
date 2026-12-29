package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HiddenBatchSplitterTest {
    @Test void behavior() {
        assertEquals(java.util.List.of(3,3,1), BatchSplitter.sizes(7,3)); assertTrue(BatchSplitter.sizes(0,2).isEmpty()); assertThrows(IllegalArgumentException.class, () -> BatchSplitter.sizes(1,0));
    }
}
