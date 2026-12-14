package bench;

import java.util.*;

public final class StockReservation {
    private final Map<String,Integer> stock = new HashMap<>();
    private final Map<String,Integer> reservations = new HashMap<>();
    public void put(String sku,int n) { stock.put(sku,n); }
    public int available(String sku) { return stock.getOrDefault(sku,0); }
    public Integer reservation(String key) { return reservations.get(key); }
    public boolean reserve(String key,String sku,int n) {
        if (n <= 0 || !stock.containsKey(sku)) return false;
        if (reservations.containsKey(key)) return reservations.get(key) == n;
        if (stock.get(sku) < n) return false;
        stock.put(sku, stock.get(sku) - n);
        reservations.put(key,n);
        return true;
    }
}
