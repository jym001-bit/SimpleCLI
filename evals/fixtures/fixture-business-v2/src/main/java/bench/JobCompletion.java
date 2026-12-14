package bench;

import java.util.*;

public final class JobCompletion {
    private final String worker="w";
    private final int leaseUntil=20;
    private String stored;
    private Integer completedAt;
    private int accepted;
    public String stored(){return stored;}
    public Integer completedAt(){return completedAt;}
    public int accepted(){return accepted;}
    public boolean finish(String by,int now,String output){
        if(!worker.equals(by) || output==null || now>leaseUntil) return false;
        if(completedAt!=null) return Objects.equals(output,stored);
        stored=output;
        completedAt=now;
        accepted++;
        return true;
    }
}
