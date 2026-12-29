package scenario;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HiddenLogRedactorTest {
    @Test void behavior() {
        assertEquals("****", LogRedactor.redact("abc")); assertNull(LogRedactor.redact(null)); assertEquals("****", LogRedactor.redact("")); assertEquals("****", LogRedactor.redact("abcd"));
    }
}
