package scenario;

public final class CouponPolicy {
    public static int discount(int total, int rate) {
        return total * rate / 100;
    }
}
