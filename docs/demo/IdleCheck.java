package com.simplecli.runtime.task;
import java.nio.file.*;
import java.util.concurrent.*;
import com.simplecli.agent.ExecutionOutcome;
class IdleCheck {
 public static void main(String[] args)throws Exception{
  CountDownLatch started=new CountDownLatch(1);
  try(var m=new DurableTaskManager(Files.createTempDirectory("idle").resolve("q.db"),p->{started.countDown();return ExecutionOutcome.completed("ok");},1)){
   m.start();Thread.sleep(1000);long n=m.emptyClaimCount();Thread.sleep(5000);n=m.emptyClaimCount()-n;
   System.out.println("empty claims / 5s = "+n+"   limit = 25");
   m.enqueue("wake"); boolean woke=started.await(2,TimeUnit.SECONDS);
   System.out.println("enqueue -> run : "+(woke?"PASS":"FAIL"));
   if(n<1||n>25||!woke)throw new AssertionError("idle worker regression");
   System.out.println("PASS");
  }
 }
}
