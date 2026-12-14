package bench;

import java.util.*;

public final class StockTransfer {
    private final Map<String,Integer> stock=new HashMap<>();
    public void put(String bin,int n){stock.put(bin,n);}
    public int get(String bin){return stock.getOrDefault(bin,0);}
    public boolean transfer(String from,String to,int n){
        if (from.equals(to) || n <= 0) return false;
        int a=get(from), b=get(to);
        if (a < n || (long) b + n > Integer.MAX_VALUE) return false;
        stock.put(from,a-n);
        stock.put(to,b+n);
        return true;
    }
}
