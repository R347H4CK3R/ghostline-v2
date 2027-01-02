package dev.dell.rsv;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Conservative, current-voice-only ETA from actual epoch events, never weighted job percent. */
public final class ProgressEta {
    private static final Pattern EPOCH = Pattern.compile(
            "^(Training .+ \\(([1-9][0-9]{0,3})/([1-9][0-9]{0,3})\\)) · epoch ([1-9][0-9]{0,6})/([1-9][0-9]{0,6})$");
    private static final String UNKNOWN = "Estimating…";
    private String voice;
    private int epoch, total, intervals;
    private long serverAt, receivedAt;
    private double rate;
    private Snapshot snapshot = Snapshot.empty();

    public synchronized void reset() {
        voice = null; epoch = total = intervals = 0;
        serverAt = receivedAt = 0; rate = 0; snapshot = Snapshot.empty();
    }

    public synchronized void observe(String stage, long serverMs, long elapsedMs) {
        if (stage == null || serverMs <= 0 || elapsedMs < 0) { reset(); return; }
        Matcher m = EPOCH.matcher(stage);
        if (!m.matches()) { reset(); return; }
        int index = Integer.parseInt(m.group(2)), voices = Integer.parseInt(m.group(3));
        int n = Integer.parseInt(m.group(4)), count = Integer.parseInt(m.group(5));
        if (index > voices || n >= count) { reset(); return; }
        String key = m.group(1);
        if (!key.equals(voice) || total != count || n < epoch || serverMs <= serverAt || elapsedMs < receivedAt) {
            if (key.equals(voice) && n == epoch && total == count) return;
            reset(); seed(key, n, count, serverMs, elapsedMs); return;
        }
        if (n == epoch) return; // replay/duplicate cannot extend confidence
        long remote = serverMs - serverAt, local = elapsedMs - receivedAt;
        double sample = (double) remote / (n - epoch);
        // Historical SSE events can arrive in a burst. Require plausible pacing on both clocks.
        if (remote < 1000 || local < Math.max(1000L, remote / 2) || local > 2.0 * remote + 2000
                || sample < 100 || sample > 3600000
                || (intervals > 0 && (sample > rate * 4 || sample * 4 < rate))) {
            reset(); seed(key, n, count, serverMs, elapsedMs); return;
        }
        rate = intervals == 0 ? sample : 0.65 * rate + 0.35 * sample;
        intervals++;
        seed(key, n, count, serverMs, elapsedMs);
        snapshot = intervals >= 2
                ? new Snapshot(receivedAt, Math.round(rate * (total - epoch)),
                    Math.min(1800000L, Math.max(90000L, Math.round(rate * 3))))
                : Snapshot.empty();
    }

    private void seed(String key, int n, int count, long serverMs, long elapsedMs) {
        voice = key; epoch = n; total = count; serverAt = serverMs; receivedAt = elapsedMs;
    }

    public synchronized Snapshot snapshot() { return snapshot; }

    /** Immutable display snapshot; no network, job data, or wall-clock lookup. */
    public static final class Snapshot {
        private static final Snapshot EMPTY = new Snapshot(-1, 0, 0);
        private final long at, remaining, staleAfter;
        private Snapshot(long at, long remaining, long staleAfter) {
            this.at = at; this.remaining = remaining; this.staleAfter = staleAfter;
        }
        public static Snapshot empty() { return EMPTY; }
        public String caption(long elapsedMs) {
            if (at < 0 || elapsedMs < at) return UNKNOWN;
            long age = elapsedMs - at;
            if (age >= staleAfter || age >= remaining || remaining > 7L * 24 * 60 * 60 * 1000) return UNKNOWN;
            long minutes = Math.max(1, (remaining - age + 59999) / 60000);
            if (minutes < 60) return "About " + minutes + " min left";
            long hours = minutes / 60, rest = minutes % 60;
            return "About " + hours + " hr" + (rest == 0 ? "" : " " + rest + " min") + " left";
        }
    }
}
