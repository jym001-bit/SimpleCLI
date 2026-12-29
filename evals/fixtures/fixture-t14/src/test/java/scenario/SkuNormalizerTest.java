package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SkuNormalizerTest {
    @Test void behavior() {
        assertEquals("ABC", SkuNormalizer.normalize("abc"));
    }
}
