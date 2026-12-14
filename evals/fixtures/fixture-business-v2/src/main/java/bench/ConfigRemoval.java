package bench;

import java.util.*;

public final class ConfigRemoval {
    public record Entry(String value,int rev,boolean fixed){}
    private final Map<String,Entry> entries=new HashMap<>();
    private final List<String> audit=new ArrayList<>();
    public void seed(String k,String v,int r,boolean fixed){entries.put(k,new Entry(v,r,fixed));}
    public Entry get(String k){return entries.get(k);}
    public List<String> audit(){return List.copyOf(audit);}
    public boolean remove(String key,int expected){
        Entry old=get(key);
        if(old==null) return false;
        if(old.fixed() || old.rev()!=expected) return false;
        entries.remove(key);
        audit.add(key);
        return true;
    }
}
