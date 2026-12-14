package bench;

import java.util.*;

public final class StockReceipt {
    private final Map<String,Integer> stock=new HashMap<>();
    private final Set<String> received=new HashSet<>();
    public int quantity(String sku) { return stock.getOrDefault(sku,0); }
    public boolean received(String id) { return received.contains(id); }
    public boolean receive(String id,String sku,int n) {
        if (id == null || id.isBlank() || sku == null || sku.isBlank() || n <= 0) return false;
        if (received.contains(id)) return true;
        int old=quantity(sku);
        if ((long) old + n > Integer.MAX_VALUE) return false;
        stock.put(sku,old+n);
        received.add(id);
        return true;
    }
}
