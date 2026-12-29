package scenario;

public final class PriceParser {
    public static long cents(String text) {
        return (long)(Double.parseDouble(text) * 100);
    }
}
