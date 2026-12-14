package bench;

import java.util.*;

public final class StockReconcile {
    public record Stock(int qty,int revision){}
    private final Map<String,Stock> items=new HashMap<>();
    public void put(String sku,int qty,int revision){items.put(sku,new Stock(qty,revision));}
    public Stock get(String sku){return items.get(sku);}
    public boolean reconcile(String sku,int count,int expectedRevision){
        Stock old=get(sku);
        if(old==null || count<0 || count>10000 || old.revision()!=expectedRevision) return false;
        if(old.qty()==count) return true;
        items.put(sku,new Stock(count,old.revision()+1));
        return true;
    }
}
