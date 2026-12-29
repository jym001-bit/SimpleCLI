package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PriceParserTest {
    @Test void behavior() {
        assertEquals(125, PriceParser.cents("1.25"));
    }
}
