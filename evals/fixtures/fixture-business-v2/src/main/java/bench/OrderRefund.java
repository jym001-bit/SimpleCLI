package bench;

import java.util.*;

public final class OrderRefund {
    private int paid=100;
    private int refunded;
    private final Map<String,Integer> refunds=new HashMap<>();
    public void cancelPayment(){paid=0;}
    public int total(){return refunded;}
    public Integer byId(String id){return refunds.get(id);}
    public boolean refund(String id,int amount){
        if(id==null || id.isBlank() || amount<=0 || paid==0) return false;
        if(refunds.containsKey(id)) return refunds.get(id)==amount;
        if(amount>paid-refunded) return false;
        refunds.put(id,amount);
        refunded+=amount;
        return true;
    }
}
