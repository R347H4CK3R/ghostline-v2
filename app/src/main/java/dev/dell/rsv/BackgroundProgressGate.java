package dev.dell.rsv;

import java.util.UUID;

/** One process-local user-initiated monitor permit. It carries no URL, token or job ID. */
public final class BackgroundProgressGate {
    private Ticket owner;
    private boolean claimed;
    public static final class Ticket {
        private final String key = UUID.randomUUID().toString();
        private final long offeredAt;
        private Ticket(long now) { offeredAt = now; }
        public String key() { return key; }
    }
    public synchronized Ticket offer(long now) {
        if (owner != null || now < 0) return null;
        owner = new Ticket(now); claimed = false; return owner;
    }
    public synchronized boolean claim(String key, long now) {
        if (owner == null || claimed || !owner.key.equals(key) || expired(owner, now)) return false;
        claimed = true; return true;
    }
    private static boolean expired(Ticket t, long now) {
        return now < t.offeredAt || now - t.offeredAt >= 10000L;
    }
    public synchronized boolean active(Ticket t) { return claimed && owner == t; }
    public synchronized boolean expirePending(Ticket t, long now) {
        if (owner != t || claimed || !expired(t, now)) return false;
        owner = null; return true;
    }
    public synchronized boolean retire(Ticket t) {
        if (owner != t) return false;
        owner = null; claimed = false; return true;
    }
    public static boolean canOffer(boolean foreground, boolean allowed, boolean activeJob) {
        return foreground && allowed && activeJob;
    }
    public static boolean keepObserving(boolean foreground, boolean exactMonitor, boolean stopRequested) {
        return foreground || (exactMonitor && !stopRequested);
    }
    public static boolean timedOut(long start, long now) {
        return now < start || now - start >= 21600000L;
    }
    /** Sanitized notification content. Never emits raw worker stage names or owner data. */
    public record Reading(boolean terminal, int percent, boolean indeterminate, String title, String detail) { }
    public static Reading project(String stage, int percent, boolean reconnecting, boolean complete, boolean failed,
                                  ProgressEta.Snapshot eta, long elapsed) {
        int bounded = Math.max(0, Math.min(100, percent));
        if (complete || failed || "Closing".equals(stage) || stage == null || stage.isEmpty())
            return new Reading(true, bounded, false, "Ghostline", "");
        if (reconnecting) return new Reading(false, bounded, false, "Reconnecting to Dell", "Current voice ETA: Estimating…");
        if ("Review voices".equals(stage)) return new Reading(false, bounded, false, "Voice review required", "Waiting for review in Ghostline");
        boolean waiting = "Connecting".equals(stage) || "Restoring job".equals(stage);
        String title = stage.startsWith("Training ") ? "Training current voice" : waiting ? "Connecting to Dell" : "Processing on Dell";
        String estimate = eta == null ? "Estimating…" : eta.caption(elapsed);
        return new Reading(false, bounded, waiting, title, "Current voice ETA: " + estimate);
    }
}
