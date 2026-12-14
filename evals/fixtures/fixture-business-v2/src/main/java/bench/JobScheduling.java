package bench;

import java.util.*;

public final class JobScheduling {
    public record Item(String id,long at){}
    private final Map<String,Item> queue=new HashMap<>();
    public void offer(String id,long at){queue.put(id,new Item(id,at));}
    public int queued(){return queue.size();}
    public List<String> drain(long now,int limit){
        if(limit<=0) return List.of();
        var batch=queue.values().stream().filter(i->i.at()<=now)
            .sorted(Comparator.comparingLong(Item::at).thenComparing(Item::id)).limit(limit).toList();
        for(Item item:batch) queue.remove(item.id());
        return batch.stream().map(Item::id).toList();
    }
}
