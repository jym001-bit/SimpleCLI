package bench;

import java.util.*;

public final class ConfigUpdate {
    public record Entry(int value,int rev){}
    private final Map<String,Entry> entries=new HashMap<>();
    public void seed(String k,int v,int r){entries.put(k,new Entry(v,r));}
    public Entry get(String k){return entries.get(k);}
    public boolean update(String key,int value,int expected){
        if(key==null || key.isBlank() || value<0 || value>600) return false;
        Entry old=entries.get(key);
        int rev=old==null?0:old.rev();
        if(rev!=expected) return false;
        if(old!=null && old.value()==value) return true;
        entries.put(key,new Entry(value,rev+1));
        return true;
    }
}
