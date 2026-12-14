package bench;

import java.util.*;

public final class OrderConfirmation {
    private final int price=100;
    private String state="OPEN", reference;
    private int settled;
    public String state(){return state;}
    public String reference(){return reference;}
    public int settled(){return settled;}
    public void expire(){state="EXPIRED";}
    public boolean confirm(String transaction,int amount){
        if(transaction==null || transaction.isBlank() || amount!=price) return false;
        if(state.equals("PAID")) return Objects.equals(reference,transaction);
        if(!state.equals("OPEN")) return false;
        reference=transaction;
        settled+=amount;
        state="PAID";
        return true;
    }
}
