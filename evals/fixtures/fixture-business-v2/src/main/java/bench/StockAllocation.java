package bench;

import java.util.*;

public final class StockAllocation {
    public record Lot(String id,int arrived,int expires,int qty){}
    private final Map<String,Lot> lots=new HashMap<>();
    public void add(Lot lot){lots.put(lot.id(),lot);}
    public int remaining(String id){return lots.get(id).qty();}
    public Map<String,Integer> allocate(int n,int today){
        if(n<=0) return Map.of();
        var ordered=lots.values().stream().filter(l -> l.expires() > today && l.qty()>0)
            .sorted(Comparator.comparingInt(Lot::arrived).thenComparing(Lot::id)).toList();
        if (ordered.stream().mapToLong(Lot::qty).sum() < n) return Map.of();
        Map<String,Integer> taken=new LinkedHashMap<>();
        for(Lot lot:ordered){
            int count=Math.min(n,lot.qty());
            taken.put(lot.id(),count);
            lots.put(lot.id(),new Lot(lot.id(),lot.arrived(),lot.expires(),lot.qty()-count));
            n-=count;
            if(n==0) break;
        }
        return taken;
    }
}
