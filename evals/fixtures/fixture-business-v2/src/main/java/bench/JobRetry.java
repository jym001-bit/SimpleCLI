package bench;

import java.util.*;

public final class JobRetry {
    private String status="FAILED";
    private int tries,nextAllowed=10;
    private String error="example";
    public void seed(int n,int cutoff){tries=n;nextAllowed=cutoff;}
    public void running(){status="RUNNING";}
    public void ready(){status="QUEUED";}
    public int tries(){return tries;}
    public String status(){return status;}
    public String error(){return error;}
    public boolean retry(int now){
        if(!status.equals("FAILED") || tries>=3 || now<nextAllowed) return false;
        tries++;
        status="QUEUED";
        error=null;
        return true;
    }
}
