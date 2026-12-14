package bench;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JobSchedulingOracleTest {
    @Test void defect1() {
        var s = new JobScheduling();
        s.offer("a",3);
        assertEquals(List.of("a"),s.drain(3,2));
    }

    @Test void defect2() {
        var s = new JobScheduling();
        s.offer("b",1);
        s.offer("a",1);
        assertEquals(List.of("a","b"),s.drain(3,2));
    }

    @Test void defect3() {
        var s = new JobScheduling();
        s.offer("a",1);
        s.offer("b",1);
        assertEquals(List.of("a"),s.drain(3,1));
        assertEquals(1,s.queued());
    }

    @Test void defect4() {
        var s = new JobScheduling();
        s.offer("a",1);
        s.offer("b",9);
        assertEquals(List.of("a"),s.drain(3,2));
        assertEquals(List.of("b"),s.drain(9,2));
    }

    @Test void defect5() {
        var s = new JobScheduling();
        s.offer("z",1);
        s.offer("a",2);
        assertEquals(List.of("z","a"),s.drain(3,2));
    }
}
