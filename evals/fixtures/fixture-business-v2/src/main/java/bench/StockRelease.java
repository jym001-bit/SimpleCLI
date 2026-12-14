package bench;

import java.util.*;

public final class StockRelease {
    private final Map<String,Integer> held = new HashMap<>();
    private int free;
    public void put(String id,int n) { held.put(id,n); }
    public int available() { return free; }
    public Integer remaining(String id) { return held.get(id); }
    public boolean release(String id,int n) {
        int previous=held.getOrDefault(id,0);
        if (n <= 0 || previous < n) return false;
        int rest=previous-n;
        if (rest == 0) held.remove(id);
        else held.put(id,rest);
        free += n;
        return true;
    }
}
