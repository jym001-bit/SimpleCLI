package bench;

import java.util.*;

public final class JobClaim {
    public record Job(String id,int ready,int order){}
    private final Map<String,Job> waiting=new HashMap<>();
    private final Map<String,String> leased=new HashMap<>();
    public void offer(String id,int ready,int order){waiting.put(id,new Job(id,ready,order));}
    public String owner(String id){return leased.get(id);}
    public Optional<String> claim(String worker,int now){
        if(worker==null || worker.isBlank()) return Optional.empty();
        var head=waiting.values().stream().filter(j->j.ready()<=now && !leased.containsKey(j.id()))
            .min(Comparator.comparingInt(Job::ready).thenComparingInt(Job::order).thenComparing(Job::id));
        if(head.isEmpty()) return Optional.empty();
        String id=head.get().id();
        leased.put(id,worker);
        return Optional.of(id);
    }
}
