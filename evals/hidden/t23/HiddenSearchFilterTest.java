package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HiddenSearchFilterTest {
    @Test void behavior() {
        assertEquals(java.util.List.of("AB","ab"), SearchFilter.prefix(java.util.List.of("AB","ab","b")," A ")); assertEquals(java.util.List.of("b"), SearchFilter.prefix(java.util.Arrays.asList(null,"b"),"")); assertThrows(IllegalArgumentException.class, () -> SearchFilter.prefix(java.util.List.of(),null));
    }
}
