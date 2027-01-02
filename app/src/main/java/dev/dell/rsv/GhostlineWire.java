package dev.dell.rsv;

import java.security.MessageDigest;
import java.util.*;

/** Exact held reviewed-voice-v1 wire adapter. Bounded data only, no model/audio synthesis. */
public final class GhostlineWire {
    public static final String PROTOCOL="ghostline-reviewed-voice-v1", DERIVATION="ffmpeg-first-10s-stem-s16le-mono-v1";
    public static final int MAX_ROWS=24, MAX_EVENTS=25, MAX_JSON=131072;
    public static final long MAX_ZIP=268435456L;
    // Source closure only. Both exact worker and Android runtime qualification are mandatory.
    public static final boolean RUNTIME_REVIEWED=false;
    private static void need(boolean b){if(!b)throw new IllegalArgumentException("Reviewed voice wire held");}
    public static String sha(byte[] x){try{byte[] d=MessageDigest.getInstance("SHA-256").digest(x);StringBuilder b=new StringBuilder(64);for(byte v:d){b.append(Character.forDigit((v>>>4)&15,16));b.append(Character.forDigit(v&15,16));}return b.toString();}catch(Exception e){throw new IllegalStateException(e);}}
    private static boolean slot(String s){return s!=null&&s.matches("voice_[1-9][0-9]{0,3}");}
    public record Candidate(String job,String manifest,String slot,int rank,String suggestion,boolean clean,boolean nonoverlap,boolean eligible,
        String sample,long sampleFrames,int sampleRate,String preview,int previewFrames,int previewRate,int previewBytes,String derivation){
        public Candidate{
            need(BatchQueue.hex32(job)&&BatchQueue.hex64(manifest)&&GhostlineWire.slot(slot)&&rank>=1&&rank<=MAX_ROWS);
            need(Set.of("review_candidate","short_preview","uncertain_preview").contains(suggestion));
            need(BatchQueue.hex64(sample)&&BatchQueue.hex64(preview)&&sampleFrames>0&&sampleFrames<=3456000000L&&sampleRate==40000);
            need(previewFrames>0&&previewFrames<=240000&&previewRate==24000&&previewBytes==previewFrames*2&&DERIVATION.equals(derivation));
            need(!eligible||(clean&&nonoverlap&&suggestion.equals("review_candidate")));
        }
        public long cleanSeconds(){return clean&&nonoverlap?sampleFrames/sampleRate:-1;}
    }
    public static boolean sameCandidate(long expectedGeneration,long currentGeneration,Candidate expected,Candidate current,String activeJob){
        return expectedGeneration==currentGeneration&&expected!=null&&expected.equals(current)&&expected.job().equals(activeJob);
    }
    public record Review(String job,String manifest,List<Candidate> candidates){public Review{candidates=List.copyOf(candidates);}}
    public record PreviewTicket(String job,String slot,String manifest,String sample,String preview,int bytes){
        public boolean matches(Candidate c){return c!=null&&job.equals(c.job())&&slot.equals(c.slot())&&manifest.equals(c.manifest())&&sample.equals(c.sample())&&preview.equals(c.preview())&&bytes==c.previewBytes();}
    }
    public record Export(String slot,String model,String voice,String sha,long bytes,String marker){
        public Export{need(GhostlineWire.slot(slot)&&BatchQueue.hex32(model)&&BatchQueue.hex32(voice)&&BatchQueue.hex64(sha)&&bytes>0&&bytes<=MAX_ZIP&&BatchQueue.hex64(marker));}
    }
    public record ReviewReceipt(String protocol,String job,String slot,boolean verified,String name,String manifest,String sample,String preview,String receipt){
        public ReviewReceipt{need(PROTOCOL.equals(protocol)&&BatchQueue.hex32(job)&&GhostlineWire.slot(slot)&&name!=null&&BatchQueue.hex64(manifest)&&BatchQueue.hex64(sample)&&BatchQueue.hex64(preview)&&(!verified?receipt==null:BatchQueue.hex64(receipt)));}
    }
    public static void capabilities(String raw){Map<String,Object> m=obj(parse(raw));keys(m,"protocol","durable_events","cancellation_receipt");need(PROTOCOL.equals(str(m,"protocol"))&&bool(m,"durable_events")&&bool(m,"cancellation_receipt"));}
    public static Review review(String raw,String expectedJob){return reviewMap(obj(parse(raw)),expectedJob);}
    public static Review reviewSse(String raw,String expectedJob){return reviewMap(sse(raw),expectedJob);}
    private static Review reviewMap(Map<String,Object> m,String expectedJob){keys(m,"protocol","job_id","manifest_sha","candidates");String job=str(m,"job_id"),manifest=str(m,"manifest_sha");need(PROTOCOL.equals(str(m,"protocol"))&&job.equals(expectedJob)&&BatchQueue.hex32(job)&&BatchQueue.hex64(manifest));
        List<?> input=list(m.get("candidates"));need(!input.isEmpty()&&input.size()<=MAX_ROWS);List<Candidate> rows=new ArrayList<>();Set<String> slots=new HashSet<>();
        for(Object value:input){Map<String,Object> r=obj(value);keys(r,"slot","rank","suggestion","clean","nonoverlap","training_eligible","sample_sha","sample_frames","sample_rate","preview_sha","preview_frames","preview_rate","preview_bytes","preview_derivation");
            Candidate c=new Candidate(job,manifest,str(r,"slot"),small(r,"rank"),str(r,"suggestion"),bool(r,"clean"),bool(r,"nonoverlap"),bool(r,"training_eligible"),str(r,"sample_sha"),number(r,"sample_frames"),small(r,"sample_rate"),str(r,"preview_sha"),small(r,"preview_frames"),small(r,"preview_rate"),small(r,"preview_bytes"),str(r,"preview_derivation"));
            need(c.rank()==rows.size()+1&&slots.add(c.slot()));rows.add(c);
        }return new Review(job,manifest,rows);
    }
    public static PreviewTicket preview(Candidate c,String job,String manifest,String sample,String preview,byte[] pcm){
        need(c!=null&&BatchQueue.hex32(job)&&BatchQueue.hex64(manifest)&&BatchQueue.hex64(sample)&&BatchQueue.hex64(preview)&&pcm!=null&&pcm.length==c.previewBytes()&&pcm.length<=480000&&sha(pcm).equals(preview));
        PreviewTicket t=new PreviewTicket(job,c.slot(),manifest,sample,preview,pcm.length);need(t.matches(c));return t;
    }
    /** Exact normalized outgoing label shared with claim and POST/SSE receipt. Skip always empty. */
    public static String requestedLabel(String input,String fallback,boolean verified){
        if(!verified)return "";need(input!=null&&fallback!=null);String v=asciiTrim(input);if(v.isEmpty())v=asciiTrim(fallback);
        need(!v.isEmpty()&&v.length()<=64);for(int i=0;i<v.length();){int cp=v.codePointAt(i);i+=Character.charCount(cp);int t=Character.getType(cp);
            need(cp==' '||!(t==Character.CONTROL||t==Character.FORMAT||t==Character.SURROGATE||t==Character.PRIVATE_USE||t==Character.UNASSIGNED||t==Character.SPACE_SEPARATOR||t==Character.LINE_SEPARATOR||t==Character.PARAGRAPH_SEPARATOR));}
        return v;
    }
    private static String asciiTrim(String s){int a=0,b=s.length();while(a<b&&s.charAt(a)==' ')a++;while(b>a&&s.charAt(b-1)==' ')b--;return s.substring(a,b);}
    private static String claimPrefix(Candidate c,boolean verified){need(c!=null);return c.job()+":"+c.slot()+":"+c.manifest()+":"+c.sample()+":"+c.preview()+":"+verified+":";}
    public static String reviewClaim(Candidate c,boolean verified,String name){need(name!=null&&name.equals(requestedLabel(name,name,verified)));return claimPrefix(c,verified)+name;}
    public static String claimName(Candidate c,boolean verified,String claim){String prefix=claimPrefix(c,verified);need(claim!=null&&claim.startsWith(prefix));String name=claim.substring(prefix.length());need(reviewClaim(c,verified,name).equals(claim));return name;}
    public static ReviewReceipt reviewReceipt(String raw,Candidate c,boolean expected,String expectedName){
        need(c!=null);Map<String,Object>m=obj(parse(raw));identity(m,c.job());return receiptMap(m,c,expected,expectedName);
    }
    private static ReviewReceipt receiptMap(Map<String,Object> m,Candidate c,boolean expected,String expectedName){keys(m,"speaker","verified","name","manifest_sha","sample_sha","preview_sha","review_receipt_sha");
        String speaker=str(m,"speaker"),manifest=str(m,"manifest_sha"),sample=str(m,"sample_sha"),preview=str(m,"preview_sha"),name=str(m,"name");boolean verified=bool(m,"verified");
        need(c!=null&&speaker.equals(c.slot())&&manifest.equals(c.manifest())&&sample.equals(c.sample())&&preview.equals(c.preview())&&verified==expected&&name.equals(expectedName)&&name.length()<=64&&name.chars().noneMatch(Character::isISOControl));
        Object receipt=m.get("review_receipt_sha");need(verified?(c.eligible()&&!name.isBlank()&&receipt instanceof String&&BatchQueue.hex64((String)receipt)):receipt==null&&name.isEmpty());
        return new ReviewReceipt(PROTOCOL,c.job(),speaker,verified,name,manifest,sample,preview,(String)receipt);
    }
    public static Export trained(String raw){return trainedMap(obj(parse(raw)));}
    public static Export trainedSse(String raw,String expectedJob){Map<String,Object>m=sse(raw);identity(m,expectedJob);return trainedMap(m);}
    private static Export trainedMap(Map<String,Object> m){keys(m,"speaker","voice_id","library_voice_id","sha256","size_bytes","export_marker");return new Export(str(m,"speaker"),str(m,"voice_id"),str(m,"library_voice_id"),str(m,"sha256"),number(m,"size_bytes"),str(m,"export_marker"));}
    public static DurableVoiceEvents.State replay(String raw,String job,DurableVoiceEvents.State prior){
        String exact=DurableVoiceEvents.jobKey(job);need(prior!=null&&exact.equals(prior.job()));List<?> rows=list(parse(raw));need(rows.size()<=MAX_EVENTS);DurableVoiceEvents.State out=prior;long preceding=-1;
        for(Object x:rows){Map<String,Object> m=obj(x);keys(m,"job","seq","id","kind","payload");String key=str(m,"job");long seq=number(m,"seq");need(key.equals(exact)&&seq>0&&(preceding<0||seq==preceding+1));preceding=seq;
            String kind=str(m,"kind");Map<String,Object> payload=obj(m.get("payload"));if(kind.equals("exported"))need(number(payload,"bytes")<=MAX_ZIP);
            out=out.apply(new DurableVoiceEvents.Event(key,seq,str(m,"id"),kind,payload));need(out.cursor()<=MAX_EVENTS);
        }return out;
    }
    private static Map<String,Object> sse(String raw){Map<String,Object> m=obj(parse(raw));String ts=str(m,"timestamp");try{java.time.Instant.parse(ts);}catch(Exception e){throw new IllegalArgumentException("Reviewed voice wire held");}m.remove("timestamp");return m;}
    private static void identity(Map<String,Object>m,String job){need(PROTOCOL.equals(str(m,"protocol"))&&BatchQueue.hex32(job)&&job.equals(str(m,"job_id")));m.remove("protocol");m.remove("job_id");}
    public record Terminal(String status,long exported,long failed,long selected){
        public boolean matches(DurableVoiceEvents.State state){if(state==null||!status.equals(state.outcome())||state.events().isEmpty())return false;var e=state.events().get(state.events().size()-1);return "terminal".equals(e.kind())&&e.payload().equals(Map.of("status",status,"exported",exported,"failed",failed,"selected",selected));}
    }
    public static Terminal doneSse(String raw,String job){Map<String,Object>m=sse(raw);identity(m,job);keys(m,"status","exported","failed","selected");long ok=number(m,"exported"),bad=number(m,"failed"),selected=number(m,"selected");return new Terminal(terminal(str(m,"status"),ok,bad,selected),ok,bad,selected);}
    public record Cancellation(String job,String receipt,int finalCursor,String finalEventId,String prefixSha){
        public Cancellation{need(BatchQueue.hex32(job)&&BatchQueue.hex64(receipt)&&finalCursor>=0&&finalCursor<=MAX_EVENTS&&BatchQueue.hex64(prefixSha)&&(finalCursor==0?finalEventId==null:BatchQueue.hex64(finalEventId)));}
        public boolean matches(DurableVoiceEvents.State s){if(s==null||!DurableVoiceEvents.jobKey(job).equals(s.job())||s.cursor()!=finalCursor)return false;String last=s.events().isEmpty()?null:s.events().get(s.events().size()-1).id();return Objects.equals(last,finalEventId)&&sha(prefix(s).getBytes(java.nio.charset.StandardCharsets.UTF_8)).equals(prefixSha);}
    }
    public static Cancellation cancellation(String raw,String job){Map<String,Object>m=obj(parse(raw));identity(m,job);keys(m,"job_key","status","receipt_sha","final_cursor","final_event_id","prefix_sha");
        int count=small(m,"final_cursor");Object last=m.get("final_event_id");need(DurableVoiceEvents.jobKey(job).equals(str(m,"job_key"))&&"canceled".equals(str(m,"status"))&&BatchQueue.hex64(str(m,"receipt_sha"))&&count<=MAX_EVENTS&&BatchQueue.hex64(str(m,"prefix_sha"))&&(count==0?last==null:last instanceof String&&BatchQueue.hex64((String)last)));
        return new Cancellation(job,str(m,"receipt_sha"),count,(String)last,str(m,"prefix_sha"));}
    public static ReviewReceipt reviewReceiptSse(String raw,Candidate c,boolean expected,String expectedName){need(c!=null);Map<String,Object>m=sse(raw);identity(m,c.job());return receiptMap(m,c,expected,expectedName);}
    public static String terminal(String status,long exported,long failed,long selected){need(selected>=1&&selected<=MAX_ROWS&&exported>=0&&failed>=0&&exported<=selected&&failed==selected-exported);String actual=failed==0?"completed":exported>0?"partial":"failed";need(actual.equals(status));return actual;}
    public static String prefix(DurableVoiceEvents.State state){need(state!=null&&state.cursor()<=MAX_EVENTS);StringJoiner out=new StringJoiner(",","[","]");for(var e:state.events())out.add(canon(Map.of("job",e.job(),"seq",e.seq(),"id",e.id(),"kind",e.kind(),"payload",e.payload())));String raw=out.toString();need(raw.length()<=MAX_JSON);return raw;}
    private static String canon(Object o){if(o instanceof String s){need(s.matches("[a-z_0-9]+"));return "\""+s+"\"";}if(o instanceof Long l){need(l>=0);return l.toString();}if(o instanceof Map<?,?> m){Map<String,Object>x=obj(m);StringJoiner j=new StringJoiner(",","{","}");new TreeMap<>(x).forEach((k,v)->j.add(canon(k)+":"+canon(v)));return j.toString();}throw new IllegalArgumentException("Reviewed voice wire held");}
    private static Object parse(String raw){need(raw!=null&&raw.length()<=MAX_JSON);return new Parser(raw).all();}
    @SuppressWarnings("unchecked") private static Map<String,Object> obj(Object x){need(x instanceof Map<?,?>);return (Map<String,Object>)x;}
    private static List<?> list(Object x){need(x instanceof List<?>);return (List<?>)x;}
    private static void keys(Map<String,Object> m,String...x){need(m.keySet().equals(Set.of(x)));}
    private static String str(Map<String,Object> m,String k){need(m.get(k) instanceof String);return (String)m.get(k);}
    private static boolean bool(Map<String,Object> m,String k){need(m.get(k) instanceof Boolean);return (Boolean)m.get(k);}
    private static long number(Map<String,Object> m,String k){need(m.get(k) instanceof Long);return (Long)m.get(k);}
    private static int small(Map<String,Object> m,String k){long n=number(m,k);need(n<=Integer.MAX_VALUE);return (int)n;}
    /** Small strict parser: duplicate keys, floats, negatives, oversized nested values denied. */
    private static final class Parser {
        final String s;int i;Parser(String s){this.s=s;}
        void ws(){while(i<s.length()&&" \n\r\t".indexOf(s.charAt(i))>=0)i++;}
        char peek(){ws();need(i<s.length());return s.charAt(i);}
        void expect(char c){need(peek()==c);i++;}
        Object all(){Object x=value(0);ws();need(i==s.length());return x;}
        Object value(int depth){need(depth<=8);char c=peek();if(c=='{'){i++;LinkedHashMap<String,Object> m=new LinkedHashMap<>();if(peek()=='}'){i++;return m;}while(true){need(m.size()<40);String k=string();expect(':');need(!m.containsKey(k));m.put(k,value(depth+1));char d=peek();i++;if(d=='}')return m;need(d==',');}}if(c=='['){i++;ArrayList<Object>a=new ArrayList<>();if(peek()==']'){i++;return a;}while(true){need(a.size()<64);a.add(value(depth+1));char d=peek();i++;if(d==']')return a;need(d==',');}}if(c=='"')return string();if(s.startsWith("true",i)){i+=4;return true;}if(s.startsWith("false",i)){i+=5;return false;}if(s.startsWith("null",i)){i+=4;return null;}need(c>='0'&&c<='9');int begin=i++;while(i<s.length()&&s.charAt(i)>='0'&&s.charAt(i)<='9')i++;need(i-begin<=19&&(i-begin==1||c!='0'));try{return Long.parseLong(s.substring(begin,i));}catch(NumberFormatException e){throw new IllegalArgumentException("Reviewed voice wire held");}}
        String string(){expect('"');StringBuilder b=new StringBuilder();while(i<s.length()){char c=s.charAt(i++);if(c=='"'){String t=b.toString();for(int j=0;j<t.length();j++){char a=t.charAt(j);if(Character.isHighSurrogate(a)){need(j+1<t.length()&&Character.isLowSurrogate(t.charAt(++j)));}else need(!Character.isLowSurrogate(a));}return t;}need(c>=32&&b.length()<256);if(c=='\\'){need(i<s.length());char e=s.charAt(i++);if(e=='u'){need(i+4<=s.length());try{c=(char)Integer.parseInt(s.substring(i,i+4),16);}catch(NumberFormatException x){throw new IllegalArgumentException("Reviewed voice wire held");}i+=4;}else{int n="\"\\/bfnrt".indexOf(e);need(n>=0);c="\"\\/\b\f\n\r\t".charAt(n);}}b.append(c);}throw new IllegalArgumentException("Reviewed voice wire held");}
    }
    private GhostlineWire(){}
}
