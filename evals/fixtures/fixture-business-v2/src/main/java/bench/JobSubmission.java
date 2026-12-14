package bench;

import java.util.*;

public final class JobSubmission {
    private final Map<String,String> jobs=new LinkedHashMap<>();
    private final int capacity=3;
    public int size(){return jobs.size();}
    public String payload(String id){return jobs.get(id);}
    public boolean submit(String id,String payload){
        if(id==null || id.isBlank() || payload==null || payload.isBlank()) return false;
        if(jobs.containsKey(id)) return jobs.get(id).equals(payload);
        if(jobs.size()>=capacity) return false;
        jobs.put(id,payload);
        return true;
    }
}
