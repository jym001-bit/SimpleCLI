package scenario;

public final class TimeRange {
    public static boolean overlaps(int start, int end, int otherStart, int otherEnd) {
        return start <= otherEnd && otherStart <= end;
    }
}
