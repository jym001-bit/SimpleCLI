package shop;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

// Only used to calibrate the defects. Never copied into a candidate's workspace.
class MutationOracleTest {
    private final UserService users = new UserService();
    private final OrderService orders = new OrderService(users);
    private final CartService cart = new CartService(orders);

    MutationOracleTest() {
        users.register("u1", "Lin", "lin@example.org");
        orders.setPrice("A", 2);
        orders.setPrice("B", 3);
    }

    @Test void m01a() {
        assertThrows(IllegalArgumentException.class, () -> cart.addItem("A", 0));
    }

    @Test void m01b() {
        assertThrows(IllegalArgumentException.class, () -> cart.addItem("A", -1));
    }

    @Test void m01c() {
        assertThrows(IllegalArgumentException.class, () -> cart.addItem("  ", 1));
    }

    @Test void m01d() {
        assertThrows(IllegalArgumentException.class, () -> cart.addItem(null, 1));
    }

    @Test void m02a() {
        assertDoesNotThrow(() -> orders.setPrice("C", 0));
    }

    @Test void m02b() {
        assertThrows(IllegalArgumentException.class, () -> orders.setPrice("C", -0.01));
    }

    @Test void m02c() {
        orders.setPrice("A", 5);
        assertEquals(10.0, orders.calculateTotal(Map.of("A", 2)));
    }

    @Test void m02d() {
        assertThrows(IllegalArgumentException.class, () -> orders.calculateTotal(Map.of("X", 1)));
    }

    @Test void m03a() {
        Order first = orders.createOrder("u1", Map.of("A", 1));
        Order second = orders.createOrder("u1", Map.of("A", 1));
        assertNotEquals(first.id(), second.id());
    }

    @Test void m03b() {
        assertEquals("u1", orders.createOrder("u1", Map.of("B", 1)).userId());
    }

    @Test void m03c() {
        var source = new HashMap<>(Map.of("A", 2));
        Order order = orders.createOrder("u1", source);
        source.clear();
        assertEquals(Map.of("A", 2), order.items());
    }

    @Test void m03d() {
        Order order = orders.createOrder("u1", Map.of("A", 2));
        assertThrows(UnsupportedOperationException.class, () -> order.items().put("B", 1));
    }

    @Test void m04a() {
        assertThrows(UnsupportedOperationException.class, () -> cart.items().put("A", 1));
    }

    @Test void m04b() {
        cart.addItem("A", 2);
        cart.addItem("B", 1);
        assertEquals(Map.of("A", 2, "B", 1), cart.checkout("u1").items());
    }

    @Test void m04c() {
        cart.addItem("A", 2);
        cart.addItem("B", 1);
        cart.checkout("u1");
        assertTrue(cart.items().isEmpty());
    }

    @Test void m04d() {
        cart.addItem("A", 2);
        assertThrows(IllegalArgumentException.class, () -> cart.checkout("missing"));
        assertEquals(Map.of("A", 2), cart.items());
    }

    @Test void m05a() {
        assertThrows(IllegalArgumentException.class, () -> users.register(" ", "B", "b@c"));
    }

    @Test void m05b() {
        assertThrows(IllegalArgumentException.class, () -> users.register("u2", "B", null));
    }

    @Test void m05c() {
        User updated = users.register("u1", "Liu", "liu@example.org");
        assertEquals(updated, users.findById("u1").orElseThrow());
    }

    @Test void m05d() {
        User old = users.findById("u1").orElseThrow();
        assertThrows(IllegalArgumentException.class, () -> users.register("u1", "Liu", "bad"));
        assertEquals(Optional.of(old), users.findById("u1"));
    }
}
