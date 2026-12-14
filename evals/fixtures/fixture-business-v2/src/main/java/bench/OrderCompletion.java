package bench;

import java.util.*;

public final class OrderCompletion {
    private String state="SHIPPED";
    private final String owner="alice";
    private int events;
    private Integer receivedAt;
    public void voidOrder(){state="VOID";}
    public void waiting(){state="PAID";}
    public String state(){return state;}
    public int events(){return events;}
    public Integer receivedAt(){return receivedAt;}
    public boolean receive(String actor,int day){
        if(!owner.equals(actor) || day<0) return false;
        if(state.equals("COMPLETE")) return true;
        if(!state.equals("SHIPPED")) return false;
        receivedAt=day;
        events++;
        state="COMPLETE";
        return true;
    }
}
