package bench;

import java.util.*;

public final class ConfigQuota {
    private final Map<String,Integer> assigned=new HashMap<>();
    private final int maximum=100;
    public int assigned(String key){return assigned.getOrDefault(key,0);}
    public int total(){return assigned.values().stream().mapToInt(Integer::intValue).sum();}
    public boolean change(String key,int n){
        if(key==null || key.isBlank() || n<0) return false;
        int remaining=maximum-total()+assigned(key);
        if(n>remaining) return false;
        if(n==0) assigned.remove(key);
        else assigned.put(key,n);
        return true;
    }
}
