package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HiddenSkuNormalizerTest {
    @Test void behavior() {
        assertEquals("AB", SkuNormalizer.normalize(" ab ")); assertThrows(IllegalArgumentException.class, () -> SkuNormalizer.normalize(null)); assertThrows(IllegalArgumentException.class, () -> SkuNormalizer.normalize(" "));
    }
}
