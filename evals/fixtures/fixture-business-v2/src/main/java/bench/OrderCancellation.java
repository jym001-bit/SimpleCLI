package bench;

import java.util.*;

public final class OrderCancellation {
    private String status="PAID";
    private final int payment;
    private final int paidAt;
    private int refunded;
    public OrderCancellation(){this(100,10);}
    public OrderCancellation(int payment,int paidAt){this.payment=payment;this.paidAt=paidAt;}
    public int refunded(){return refunded;}
    public String state(){return status;}
    public void ship(){ status="SHIPPED"; }
    public boolean cancel(int time){
        if(status.equals("CANCELLED")) return true;
        if(!status.equals("PAID") || time<paidAt || time-paidAt>30) return false;
        refunded+=payment;
        status="CANCELLED";
        return true;
    }
}
