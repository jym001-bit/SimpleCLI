package bench;

import java.util.*;

public final class OrderReturn {
    public record Return(String sku,int n){}
    private final Map<String,Integer> delivered=new HashMap<>(), returned=new HashMap<>();
    private final Map<String,Return> receipts=new HashMap<>();
    private int cents;
    public void seed(String sku,int n){delivered.put(sku,n);}
    public int returned(String sku){return returned.getOrDefault(sku,0);}
    public int cents(){return cents;}
    public boolean register(String id,String sku,int n,int day){
        if(n<=0 || day<0 || day>14) return false;
        var mark=new Return(sku,n);
        if(receipts.containsKey(id)) return receipts.get(id).equals(mark);
        if(n>delivered.getOrDefault(sku,0)-returned(sku)) return false;
        receipts.put(id,mark);
        returned.merge(sku,n,Integer::sum);
        cents+=n*900;
        return true;
    }
}
