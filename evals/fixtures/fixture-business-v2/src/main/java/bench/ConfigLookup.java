package bench;

import java.util.*;

public final class ConfigLookup {
    private final Map<String,String> defaults=new HashMap<>(), local=new HashMap<>();
    public void putGlobal(String key,String value){defaults.put(key,value);}
    public void putLocal(String env,String key,String value){local.put(env+":"+key,value);}
    public String resolve(String env,String key,String fallback){
        String scoped=env+":"+key;
        if(local.containsKey(scoped)) return local.get(scoped);
        if(defaults.containsKey(key)) return defaults.get(key);
        return fallback;
    }
}
