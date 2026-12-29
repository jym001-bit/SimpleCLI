package scenario;

public final class DeliveryFee {
    public static int fee(int amount) {
        return amount > 100 ? 0 : 8;
    }
}
