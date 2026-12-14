package bench;

import java.util.*;

public final class OrderShipment {
    private final Map<String,Integer> pending=new HashMap<>();
    private final Map<String,Integer> sent=new HashMap<>();
    public void put(String sku,int n){pending.put(sku,n);}
    public int left(String sku){return pending.getOrDefault(sku,0);}
    public Map<String,Integer> sent(){return Map.copyOf(sent);}
    public boolean complete(){return !pending.isEmpty() && pending.values().stream().allMatch(n->n==0);}
    public boolean ship(Map<String,Integer> batch){
        if(batch.isEmpty()) return false;
        for(var e:batch.entrySet()) {
            if(e.getValue()<=0 || e.getValue()>left(e.getKey())) return false;
        }
        for(var e:batch.entrySet()){
            pending.merge(e.getKey(),-e.getValue(),Integer::sum);
            sent.merge(e.getKey(),e.getValue(),Integer::sum);
        }
        return true;
    }
}
