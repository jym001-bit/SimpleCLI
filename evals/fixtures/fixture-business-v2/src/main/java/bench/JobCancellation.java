package bench;

import java.util.*;

public final class JobCancellation {
    private String state="QUEUED";
    private boolean stopRequested;
    private int notifications;
    public void start(){state="RUNNING";}
    public void finish(){state="DONE";}
    public String state(){return state;}
    public int notifications(){return notifications;}
    public boolean stopRequested(){return stopRequested;}
    public boolean cancel(){
        if(state.equals("CANCELLED") || stopRequested) return true;
        if(state.equals("QUEUED")) {state="CANCELLED"; notifications++; return true;}
        if(!state.equals("RUNNING")) return false;
        stopRequested=true;
        notifications++;
        return true;
    }
}
