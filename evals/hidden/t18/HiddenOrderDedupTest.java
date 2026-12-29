package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HiddenOrderDedupTest {
    @Test void behavior() {
        assertEquals(java.util.List.of("b","a"), OrderDedup.unique(java.util.List.of("b","a","b"))); var a=new java.util.ArrayList<>(java.util.List.of("a","a")); var r=OrderDedup.unique(a); a.add("b"); assertEquals(java.util.List.of("a"),r); assertThrows(UnsupportedOperationException.class, () -> r.add("c"));
    }
}
