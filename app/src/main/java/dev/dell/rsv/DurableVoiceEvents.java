package dev.dell.rsv;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Held metadata reducer for exact durable event protocol. No file delivery/network or server activation. */
public final class DurableVoiceEvents {
    private static final Set<String> FAILURES=Set.of("training_failed","quality_held","export_held","insufficient_clean","canceled");
    public record Event(String job,long seq,String id,String kind,Map<String,Object> payload) {
        public Event { payload=Map.copyOf(payload); }
    }
    private static void need(boolean ok){if(!ok)throw new IllegalArgumentException("Durable metadata held");}
    private static String sha(String s) {
        try { byte[] data=MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.US_ASCII));
            StringBuilder b=new StringBuilder();for(byte x:data)b.append(String.format(Locale.ROOT,"%02x",x&255));return b.toString(); }
        catch(Exception e){throw new IllegalStateException(e);}
    }
    public static String jobKey(String uuid){need(BatchQueue.hex32(uuid));return sha("GHOSTLINE-JOB-V1\0"+uuid);}
    private static String canonical(Map<String,?> map){
        StringJoiner out=new StringJoiner(",","{","}");
        for(var row:new TreeMap<>(map).entrySet()){
            need(row.getKey().matches("[a-z_0-9]+"));Object value=row.getValue();String literal;
            if(value instanceof String s){need(s.matches("[a-z_0-9]+"));literal="\""+s+"\"";}
            else if(value instanceof Long l){need(l>=0);literal=Long.toString(l);}
            else if(value instanceof Map<?,?> m){Map<String,Object> x=new HashMap<>();for(var e:m.entrySet()){need(e.getKey() instanceof String);x.put((String)e.getKey(),e.getValue());}literal=canonical(x);}
            else throw new IllegalArgumentException("Durable metadata held");
            out.add("\""+row.getKey()+"\":"+literal);
        }
        return out.toString();
    }
    private static long num(Map<String,Object> p,String k){need(p.get(k) instanceof Long);long n=(Long)p.get(k);need(n>=0);return n;}
    private static String str(Map<String,Object> p,String k){need(p.get(k) instanceof String);return (String)p.get(k);}
    private static String id(String job,long seq,String kind,Map<String,Object> p){
        return sha(canonical(Map.of("job",job,"seq",seq,"kind",kind,"payload",p)));
    }
    public static Event event(String job,long seq,String kind,Map<String,Object> p){Event e=new Event(job,seq,id(job,seq,kind,p),kind,p);check(e);return e;}
    private static void check(Event e){
        need(e!=null&&BatchQueue.hex64(e.job())&&e.seq()>0&&e.seq()<=10000&&id(e.job(),e.seq(),e.kind(),e.payload()).equals(e.id()));
        Map<String,Object> p=e.payload();
        switch(e.kind()){
            case "exported" -> {
                need(p.keySet().equals(Set.of("slot","model","voice","sha256","bytes","marker","attempt"))&&
                    str(p,"slot").matches("voice_[1-9][0-9]{0,3}")&&BatchQueue.hex32(str(p,"model"))&&BatchQueue.hex32(str(p,"voice"))&&BatchQueue.hex32(str(p,"attempt"))&&BatchQueue.hex64(str(p,"sha256"))&&BatchQueue.hex64(str(p,"marker"))&&num(p,"bytes")>0&&num(p,"bytes")<=1073741824L);
            }
            case "voice_failed" -> need(p.keySet().equals(Set.of("slot","model","reason"))&&str(p,"slot").matches("voice_[1-9][0-9]{0,3}")&&BatchQueue.hex32(str(p,"model"))&&FAILURES.contains(str(p,"reason")));
            case "terminal" -> {
                need(p.keySet().equals(Set.of("status","exported","failed","selected"))&&Set.of("completed","partial","failed").contains(str(p,"status")));
                long selected=num(p,"selected"),exported=num(p,"exported"),failed=num(p,"failed");
                need(selected>0&&selected<=10000&&exported<=selected&&failed==selected-exported);
            }
            default -> throw new IllegalArgumentException("Durable metadata held");
        }
    }
    public static final class State {
        private final String job;
        private final List<Event> events;
        private final List<Event> exports;
        private final Set<String> slots,models;
        private final String outcome;
        private State(String j,List<Event> e,List<Event>x,Set<String>s,Set<String>m,String o){job=j;events=List.copyOf(e);exports=List.copyOf(x);slots=Set.copyOf(s);models=Set.copyOf(m);outcome=o;}
        public String job(){return job;}public List<Event> events(){return events;}public List<Event> exports(){return exports;}public int cursor(){return events.size();}public String outcome(){return outcome;}
        public State apply(Event e){
            check(e);need(job.equals(e.job()));
            if(e.seq()<=events.size()){need(events.get((int)e.seq()-1).equals(e));return this;}
            need(e.seq()==events.size()+1L&&outcome.equals("running"));
            var all=new ArrayList<>(events);all.add(e);
            var results=new ArrayList<>(exports);var seen=new HashSet<>(slots);var usedModels=new HashSet<>(models);String status=outcome;
            if(e.kind().equals("terminal")){
                int ok=exports.size(),bad=slots.size()-ok;
                status=bad==0?"completed":ok>0?"partial":"failed";
                need(status.equals(str(e.payload(),"status"))&&num(e.payload(),"exported")==ok&&num(e.payload(),"failed")==bad&&num(e.payload(),"selected")==slots.size());
            }else{
                need(seen.add(str(e.payload(),"slot"))&&usedModels.add(str(e.payload(),"model")));
                if(e.kind().equals("exported"))results.add(e);
            }
            return new State(job,all,results,seen,usedModels,status);
        }
    }
    public static State replay(String job,List<Event> prefix){
        need(BatchQueue.hex64(job));State s=new State(job,List.of(),List.of(),Set.of(),Set.of(),"running");
        for(Event e:prefix)s=s.apply(e);return s;
    }
    private DurableVoiceEvents(){}
}
