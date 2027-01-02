package dev.dell.rsv;

import java.util.List;
import java.util.Map;

public final class BatchLifecycleCases {
    private static int n;
    private static void ok(boolean v,String why) { if(!v)throw new AssertionError(why);n++; }
    private static void denial(Runnable r,String why) { try{r.run();throw new AssertionError(why);}catch(IllegalArgumentException|IllegalStateException expected){n++;} }
    private static String h(String x,int n){return x.repeat(n);}
    public static void main(String[] args) {
        var q=BatchQueue.create(List.of("ABCDEFGHIJK","LMNOPQRSTUV","12345678901"));
        ok(q.entries().size()==3 && q.nextIndex()==0,"bounded ordered queue");
        denial(()->BatchQueue.create(List.of("ABCDEFGHIJK","ABCDEFGHIJK")),"same normalized source duplicate");
        denial(()->BatchQueue.create(List.of("bad")),"invalid canonical source");
        denial(()->BatchQueue.create(List.of("ABCDEFGHIJK","LMNOPQRSTUV","12345678901","12345678902","12345678903","12345678904","12345678905","12345678906","12345678907")),"maximum8");
        q=q.begin(0);ok(q.nextIndex()==-1,"one outstanding POST");
        var ambiguous=q.recover();ok(ambiguous.entries().get(0).phase()==BatchQueue.Phase.HELD&&ambiguous.nextIndex()==-1,"interrupted POST is never resent");
        var hold=ambiguous;denial(()->hold.retry(0),"ambiguous retry denied");
        q=q.accept(0,h("a",32));ok(q.activeIndex()==0&&q.nextIndex()==-1,"exact known remote job resumes");
        ok(q.recover().entries().get(0).jobId().equals(h("a",32)),"reopen exact active ID");
        var export=new BatchQueue.Export("voice_1","Unknown voice 1",h("b",32),h("c",64),17);
        q=q.exported(0,export);ok(q.exported(0,export).entries().get(0).exports().size()==1,"duplicate legacy event no duplicate metadata");
        q=q.terminal(0,false);ok(q.entries().get(0).phase()==BatchQueue.Phase.PARTIAL&&q.nextIndex()==1,"A export then B failure truthful partial");
        var partial=q;denial(()->partial.retry(0),"partial cannot reprocess automatically");
        q=q.begin(1).reject(1);ok(q.nextIndex()==-1,"pre-admission rejected requires explicit retry");
        q=q.retry(1);ok(q.nextIndex()==1,"safe rejected retry after explicit action");
        q=q.skip(2);ok(q.entries().get(2).phase()==BatchQueue.Phase.CANCELED,"pending cancel no worker action");
        q=q.begin(1).accept(1,h("d",32)).cancel(1);ok(q.nextIndex()==-1,"exact canceled active and no pending");
        ok(q.entries().get(0).exports().get(0).version().equals(h("b",32)),"previous per-video export retained");

        String job=DurableVoiceEvents.jobKey(h("a",32));
        ok(job.equals("e21a7a5ad84875ccd8503aedfeb5e336a792aa5f2099169eb83efaad64d5b998"),"independent Python canonical job vector");
        Map<String,Object> A=Map.of("slot","voice_1","model",h("1",32),"voice",h("2",32),"sha256",h("3",64),"bytes",17L,"marker",h("4",64),"attempt",h("5",32));
        Map<String,Object> B=Map.of("slot","voice_2","model",h("6",32),"reason","training_failed");
        Map<String,Object> terminal=Map.of("status","partial","exported",1L,"failed",1L,"selected",2L);
        var e1=DurableVoiceEvents.event(job,1,"exported",A);
        ok(e1.id().equals("d2295e36c9cac5af8e343a5e741ac1755c2f8509ad940e69bb9a0268b66829f3"),"independent Python canonical event vector");
        var e2=DurableVoiceEvents.event(job,2,"voice_failed",B);
        var e3=DurableVoiceEvents.event(job,3,"terminal",terminal);
        var state=DurableVoiceEvents.replay(job,List.of(e1));
        ok(state.exports().size()==1 && state.cursor()==1,"durable A metadata committed");
        // Connection dropped; monitor timeout is a local state, not worker cancellation.
        var restored=DurableVoiceEvents.replay(job,state.events());
        restored=restored.apply(e1).apply(e2).apply(e3);
        ok(restored.exports().size()==1&&restored.cursor()==3&&restored.outcome().equals("partial"),"reconnect A replay/B failed, A exactly once, truthful terminal");
        ok(restored.apply(e3).cursor()==3,"terminal replay no new effect");
        var initial=DurableVoiceEvents.replay(job,List.of());
        denial(()->initial.apply(e2),"gap rejected");
        denial(()->initial.apply(new DurableVoiceEvents.Event(job,1,h("0",64),"exported",A)),"event digest mismatch denied");
        var s1=state;
        denial(()->s1.apply(DurableVoiceEvents.event(job,1,"exported",Map.of("slot","voice_1","model",h("1",32),"voice",h("2",32),"sha256",h("7",64),"bytes",17L,"marker",h("4",64),"attempt",h("5",32)))),"changed replay rejected");
        denial(()->s1.apply(DurableVoiceEvents.event(job,2,"terminal",Map.of("status","completed","exported",1L,"failed",0L,"selected",2L))),"dishonest terminal counts rejected");
        var eta=new ProgressEta();eta.observe("Training A (1/2) · epoch 1/20",100000,1000);eta.observe("Training A (1/2) · epoch 2/20",110000,11000);eta.observe("Training A (1/2) · epoch 3/20",120000,21000);
        eta.reset();ok(eta.snapshot().caption(21000).equals("Estimating…"),"connection drop invalidates old countdown");
        ok(BackgroundProgressGate.project("Training A",35,true,false,false,eta.snapshot(),21000).detail().contains("Estimating"),"reconnect notification truthful");
        ok(BackgroundProgressGate.timedOut(1000,21601000)&&!restored.outcome().equals("canceled"),"monitor timeout not worker cancel");
        String key=BatchQueue.deliveryKey(h("2",32),h("3",64),17);
        ok(key.equals(BatchQueue.deliveryKey(h("2",32),h("3",64),17)),"exact version digest and byte delivery identity");
        ok(!key.equals(BatchQueue.deliveryKey(h("2",32),h("3",64),18)),"changed bytes distinct receipt");
        ok(BatchQueue.deliveryMayBegin(null)&&!BatchQueue.deliveryMayBegin("pending")&&!BatchQueue.deliveryMayBegin("saved")&&!BatchQueue.deliveryMayBegin("unknown"),"only absent durable delivery permits write");
        denial(()->BatchQueue.deliveryKey("bad",h("3",64),17),"invalid delivery identity rejected");
        // Barrier interleavings: durable stop first, terminal first, next admission first.
        var a=BatchQueue.create(List.of("abcdefghijk","ZYXWVUTSRQP")).begin(0).accept(0,h("a",32));
        var paused=a.pauseFor(h("a",32));
        ok(paused.paused()&&paused.nextIndex()<0&&paused.activeIndex()==0,"stop first retains exact active job");
        var ended=paused.terminal(0,false);
        ok(ended.paused()&&ended.nextIndex()<0&&!ended.complete(),"terminal after stop never admits next");
        var endedFirst=a.terminal(0,false).pauseFor(h("a",32));
        ok(endedFirst.paused()&&endedFirst.nextIndex()<0,"terminal first but stop before begin pauses queue");
        var admitted=a.terminal(0,false).begin(1);
        var deferred=admitted.deferBeforePost(1).pauseFor(h("a",32));
        ok(deferred.paused()&&deferred.entries().get(1).phase()==BatchQueue.Phase.QUEUED,"stop between reserve and actual transport retracts only unissued request");
        denial(()->admitted.pauseFor(h("a",32)),"stale stop cannot touch next submitting job");
        denial(()->admitted.accept(1,h("b",32)).pauseFor(h("a",32)),"stale stop cannot touch next accepted job");
        ok(ended.resume().nextIndex()==1,"explicit resume only admits next after paused terminal");
        ok(new BatchQueue(paused.batchId(),paused.entries(),paused.pauseJob()).paused(),"durable stop roundtrip");
        ok(BatchQueue.recordSizeAllowed(262144)&&!BatchQueue.recordSizeAllowed(262145),"raw serialized bound");
        var many=new java.util.ArrayList<BatchQueue.Export>();
        for(int i=0;i<512;i++) many.add(new BatchQueue.Export("voice_"+i,"Unknown",String.format("%032x",i),h("a",64),1));
        ok(new BatchQueue.Entry("abcdefghijk",h("1",32),BatchQueue.Phase.ACTIVE,h("2",32),List.of(),many).exports().size()==512,"exact 512 bound");
        many.add(new BatchQueue.Export("voice_512","Unknown",String.format("%032x",512),h("a",64),1));
        denial(()->new BatchQueue.Entry("abcdefghijk",h("1",32),BatchQueue.Phase.ACTIVE,h("2",32),List.of(),many),"513 export rejected before commit");
        System.out.println("PASS "+n+" batch/lifecycle/reconnect assertions");
    }
}
