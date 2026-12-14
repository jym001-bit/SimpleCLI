package bench;

import java.util.*;

public final class ConfigRollback {
    private final Map<String,String> current=new HashMap<>();
    private final Map<String,Map<String,String>> versions=new HashMap<>();
    private int version;
    public int version(){return version;}
    public void set(String k,String v){current.put(k,v); version++;}
    public Map<String,String> values(){return Map.copyOf(current);}
    public boolean checkpoint(String label){return versions.putIfAbsent(label,new HashMap<>(current))==null;}
    public boolean restore(String label,int expected){
        var snapshot=versions.get(label);
        if(snapshot==null || expected!=version) return false;
        current.clear();
        current.putAll(snapshot);
        version++;
        return true;
    }
}
