package bench;

import java.util.*;

public final class ConfigBatch {
    private final Map<String,Integer> values=new HashMap<>();
    private int revision;
    public void seed(String k,int v){values.put(k,v);}
    public Integer get(String k){return values.get(k);}
    public int revision(){return revision;}
    public boolean apply(Map<String,Integer> patch,int expected){
        if(expected!=revision || patch.isEmpty()) return false;
        var next=new HashMap<>(values);
        for(var e:patch.entrySet()){
            String k=e.getKey(); Integer v=e.getValue();
            if(k==null || k.isBlank() || (v!=null && (v<0 || v>99))) return false;
            if(v==null) next.remove(k);
            else next.put(k,v);
        }
        values.clear();
        values.putAll(next);
        revision++;
        return true;
    }
}
