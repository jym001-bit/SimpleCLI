package scenario;

public final class StockReservation {
    public static int remaining(int stock, int requested) {
        return stock - requested;
    }
}
