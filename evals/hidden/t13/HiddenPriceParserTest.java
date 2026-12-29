package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HiddenPriceParserTest {
    @Test void behavior() {
        assertEquals(29, PriceParser.cents("0.29")); assertEquals(100, PriceParser.cents(" 1.00 ")); assertThrows(IllegalArgumentException.class, () -> PriceParser.cents("0.001")); assertThrows(IllegalArgumentException.class, () -> PriceParser.cents("-1"));
    }
}
