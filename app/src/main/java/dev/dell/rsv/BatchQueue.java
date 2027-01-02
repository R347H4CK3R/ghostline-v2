package dev.dell.rsv;

import java.util.*;

/** Immutable, bounded, one-submission-at-a-time queue. No network or credentials. */
public final class BatchQueue {
    public static final int MAX = 8, MAX_EXPORTS = 512, MAX_RECORD_CHARS = 262144;
    public enum Phase { QUEUED, SUBMITTING, ACTIVE, COMPLETED, PARTIAL, FAILED, REJECTED, CANCELED, HELD }
    public record Export(String slot, String label, String version, String sha, long bytes, String libraryVoice, String marker, String attempt, String eventId) {
        public Export(String slot,String label,String version,String sha,long bytes){this(slot,label,version,sha,bytes,null,null,null,null);}
        public Export {
            require(slot != null && slot.matches("voice_[0-9]+(?:_face_[0-9]+)?"));
            require(label != null && !label.isBlank() && label.length() <= 64 && label.chars().noneMatch(Character::isISOControl));
            require(hex32(version) && hex64(sha) && bytes > 0 && bytes <= 1073741824L);
            require((libraryVoice==null&&marker==null&&attempt==null&&eventId==null)||(hex32(libraryVoice)&&hex64(marker)&&hex32(attempt)&&hex64(eventId)&&bytes<=268435456L));
        }
    }
    public record Entry(String sourceId, String requestId, Phase phase, String jobId, List<String> priorJobs, List<Export> exports) {
        public Entry {
            require(sourceId != null && sourceId.matches("[A-Za-z0-9_-]{11}") && hex32(requestId) && phase != null);
            require(jobId == null || hex32(jobId));
            require((phase != Phase.ACTIVE && phase != Phase.COMPLETED && phase != Phase.PARTIAL && phase != Phase.FAILED) || jobId != null);
            require((phase != Phase.QUEUED && phase != Phase.SUBMITTING && phase != Phase.REJECTED && phase != Phase.HELD) || jobId == null);
            priorJobs=List.copyOf(priorJobs); exports=List.copyOf(exports);
            require(priorJobs.size()<=32 && priorJobs.stream().allMatch(BatchQueue::hex32) && new HashSet<>(priorJobs).size()==priorJobs.size());
            require(jobId == null || !priorJobs.contains(jobId));
            require(exports.size() <= MAX_EXPORTS);
            Set<String> versions=new HashSet<>(),slots=new HashSet<>();
            for(Export x:exports)require(versions.add(x.version()) && slots.add(x.slot()));
            require(exports.isEmpty() || jobId != null);
        }
        Entry change(Phase p,String id,List<String> history,List<Export> results){return new Entry(sourceId,requestId,p,id,history,results);}
    }
    private final String batchId, pauseJob;
    private final List<Entry> entries;
    public BatchQueue(String id,List<Entry> roster){ this(id,roster,null); }
    public BatchQueue(String id,List<Entry> roster,String pausedJob){
        require(hex32(id)&&roster!=null&&roster.size()>=1&&roster.size()<=MAX);
        entries=List.copyOf(roster);batchId=id;
        Set<String> sources=new HashSet<>(),requestIds=new HashSet<>(),jobIds=new HashSet<>();
        int unresolved=0;
        for(Entry x:entries){
            require(sources.add(x.sourceId())&&requestIds.add(x.requestId()));
            if(x.jobId()!=null)require(jobIds.add(x.jobId()));
            for(String j:x.priorJobs())require(jobIds.add(j));
            if(blocking(x.phase()))unresolved++;
        }
        require(unresolved<=1);
        require(pausedJob==null||(hex32(pausedJob)&&entries.stream().anyMatch(e->pausedJob.equals(e.jobId()))));
        pauseJob=pausedJob;
    }
    private static boolean blocking(Phase p){return p==Phase.SUBMITTING||p==Phase.ACTIVE||p==Phase.REJECTED||p==Phase.HELD;}
    private static String random(){return UUID.randomUUID().toString().replace("-","");}
    static boolean hex32(String s){return s!=null&&s.matches("[0-9a-f]{32}");}
    static boolean hex64(String s){return s!=null&&s.matches("[0-9a-f]{64}");}
    static void require(boolean v){if(!v)throw new IllegalArgumentException("Batch state held");}
    public static BatchQueue create(List<String> ids){
        require(ids!=null&&ids.size()>=1&&ids.size()<=MAX);
        ArrayList<Entry> x=new ArrayList<>();
        for(String id:ids)x.add(new Entry(id,random(),Phase.QUEUED,null,List.of(),List.of()));
        return new BatchQueue(random(),x);
    }
    public String batchId(){return batchId;}
    public List<Entry> entries(){return entries;}
    public int activeIndex(){for(int i=0;i<entries.size();i++)if(entries.get(i).phase()==Phase.ACTIVE)return i;return -1;}
    public boolean paused(){return pauseJob!=null;}
    public String pauseJob(){return pauseJob;}
    public BatchQueue pauseFor(String expected){
        require(hex32(expected)&&(!paused()||pauseJob.equals(expected)));
        require(entries.stream().anyMatch(x->expected.equals(x.jobId())));
        require(entries.stream().noneMatch(x->blocking(x.phase())&&!expected.equals(x.jobId())));
        return paused()?this:new BatchQueue(batchId,entries,expected);
    }
    public BatchQueue resume(){return paused()?new BatchQueue(batchId,entries,null):this;}
    public static boolean recordSizeAllowed(int size){return size>=0&&size<=MAX_RECORD_CHARS;}
    public int nextIndex(){
        if(paused())return -1;
        if(entries.stream().anyMatch(x->blocking(x.phase())))return -1;
        for(int i=0;i<entries.size();i++)if(entries.get(i).phase()==Phase.QUEUED)return i;return -1;
    }
    private Entry at(int i){require(i>=0&&i<entries.size());return entries.get(i);}
    private BatchQueue with(int i,Entry e){ArrayList<Entry> x=new ArrayList<>(entries);x.set(i,e);return new BatchQueue(batchId,x,pauseJob);}
    public BatchQueue begin(int i){require(nextIndex()==i);Entry x=at(i);return with(i,x.change(Phase.SUBMITTING,null,x.priorJobs(),List.of()));}
    public BatchQueue accept(int i,String id){Entry x=at(i);require(x.phase()==Phase.SUBMITTING&&hex32(id));return with(i,x.change(Phase.ACTIVE,id,x.priorJobs(),List.of()));}
    /** Only caller holding serialized admission may invoke before any transport was started. */
    public BatchQueue deferBeforePost(int i){Entry x=at(i);require(x.phase()==Phase.SUBMITTING);return with(i,x.change(Phase.QUEUED,null,x.priorJobs(),List.of()));}
    public BatchQueue reject(int i){Entry x=at(i);require(x.phase()==Phase.SUBMITTING);return with(i,x.change(Phase.REJECTED,null,x.priorJobs(),List.of()));}
    public BatchQueue hold(int i){Entry x=at(i);require(x.phase()==Phase.SUBMITTING);return with(i,x.change(Phase.HELD,null,x.priorJobs(),List.of()));}
    public BatchQueue recover(){for(int i=0;i<entries.size();i++)if(at(i).phase()==Phase.SUBMITTING)return hold(i);return this;}
    public BatchQueue exported(int i,Export e){
        Entry x=at(i);require(x.phase()==Phase.ACTIVE&&e!=null);
        for(Export prior:x.exports()){
            if(prior.equals(e))return this;
            require(!prior.version().equals(e.version())&&!prior.slot().equals(e.slot()));
        }
        require(x.exports().size()<MAX_EXPORTS);
        ArrayList<Export> next=new ArrayList<>(x.exports());next.add(e);return with(i,x.change(Phase.ACTIVE,x.jobId(),x.priorJobs(),next));
    }
    public BatchQueue terminal(int i,boolean success){
        Entry x=at(i);require(x.phase()==Phase.ACTIVE&&(!success||!x.exports().isEmpty()));
        Phase p=success?Phase.COMPLETED:x.exports().isEmpty()?Phase.FAILED:Phase.PARTIAL;
        return with(i,x.change(p,x.jobId(),x.priorJobs(),x.exports()));
    }
    public BatchQueue skip(int i){Entry x=at(i);require(x.phase()==Phase.QUEUED||x.phase()==Phase.REJECTED);return with(i,x.change(Phase.CANCELED,null,x.priorJobs(),List.of()));}
    public BatchQueue cancel(int i){Entry x=at(i);require(x.phase()==Phase.ACTIVE);return with(i,x.change(Phase.CANCELED,x.jobId(),x.priorJobs(),x.exports()));}
    public BatchQueue retry(int i){
        Entry x=at(i);require((x.phase()==Phase.REJECTED||x.phase()==Phase.FAILED)&&x.exports().isEmpty());
        require(entries.stream().noneMatch(e->e!=x&&blocking(e.phase())));
        ArrayList<String> history=new ArrayList<>(x.priorJobs());if(x.jobId()!=null)history.add(x.jobId());
        return with(i,new Entry(x.sourceId(),random(),Phase.QUEUED,null,history,List.of()));
    }
    public static String deliveryKey(String version,String sha,long bytes) {
        require(hex32(version)&&hex64(sha)&&bytes>0&&bytes<=1073741824L);
        return "delivery_"+version+"_"+sha+"_"+bytes;
    }
    public static boolean deliveryMayBegin(String stored){return stored==null;}
    public long completed(){return entries.stream().filter(x->x.phase()==Phase.COMPLETED).count();}
    public long partial(){return entries.stream().filter(x->x.phase()==Phase.PARTIAL).count();}
    public long failed(){return entries.stream().filter(x->x.phase()==Phase.FAILED||x.phase()==Phase.REJECTED).count();}
    public long canceled(){return entries.stream().filter(x->x.phase()==Phase.CANCELED).count();}
    public boolean complete(){return entries.stream().noneMatch(x->x.phase()==Phase.QUEUED||blocking(x.phase()));}
}
