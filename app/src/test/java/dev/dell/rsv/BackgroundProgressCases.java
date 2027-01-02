package dev.dell.rsv;

public final class BackgroundProgressCases {
    private static int passed;
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        passed++;
    }
    public static void main(String[] args) {
        check(BackgroundProgressGate.canOffer(true,true,true) && !BackgroundProgressGate.canOffer(false,true,true)
            && !BackgroundProgressGate.canOffer(true,false,true) && !BackgroundProgressGate.canOffer(true,true,false), "only visible owner action, notification permission, active job");
        check(BackgroundProgressGate.keepObserving(true,false,false), "foreground remains independently functional");
        check(!BackgroundProgressGate.keepObserving(false,false,false), "hidden without monitor pauses existing observer");
        check(BackgroundProgressGate.keepObserving(false,true,false), "hidden active monitor keeps sole observer");
        check(!BackgroundProgressGate.keepObserving(false,true,true), "stop/revoke pauses hidden observer");
        BackgroundProgressGate gate = new BackgroundProgressGate();
        var a = gate.offer(1000);
        check(a != null && gate.offer(1001) == null, "single handoff");
        check(!gate.claim("unrelated", 1002), "bad token cannot claim");
        check(gate.claim(a.key(), 1003) && gate.active(a), "exact foreground handoff");
        check(!gate.claim(a.key(), 1004), "duplicate service start cannot claim twice");
        check(gate.retire(a), "explicit retirement");
        var b = gate.offer(2000);
        check(b != null && !gate.retire(a) && !gate.claim(a.key(), 2001), "stale owner cannot affect next session");
        check(!gate.claim(b.key(), 12000), "late handoff expires");
        check(gate.expirePending(b, 12000), "expired pending releases monitoring");
        var c = gate.offer(13000);
        check(c != null && gate.claim(c.key(), 13001), "fresh explicit action only");
        check(!gate.expirePending(c, 999999), "active service not expired by handoff timer");
        check(gate.retire(c) && !gate.active(c), "clean retirement no restart");
        check(!BackgroundProgressGate.timedOut(1000, 1000+21600000-1) &&
            BackgroundProgressGate.timedOut(1000, 1000+21600000), "bounded six-hour source budget");
        check(BackgroundProgressGate.timedOut(1000, 999), "monotonic rollback held");

        ProgressEta eta = new ProgressEta();
        eta.observe("Training Secret Name (1/2) · epoch 1/20", 100000, 1000);
        eta.observe("Training Secret Name (1/2) · epoch 2/20", 110000, 11000);
        eta.observe("Training Secret Name (1/2) · epoch 3/20", 120000, 21000);
        var p = BackgroundProgressGate.project("Training Secret Name (1/2)", 46, false, false, false, eta.snapshot(), 21000);
        check(!p.terminal() && p.percent() == 46 && p.detail().contains("About 3 min"), "live measured progress and ETA");
        check(!p.title().contains("Secret") && !p.detail().contains("Secret"), "notification excludes raw private labels");
        var rec = BackgroundProgressGate.project("Training Secret Name", 46, true, false, false, eta.snapshot(), 21000);
        check(rec.percent() == 46 && rec.detail().contains("Estimating") && !rec.detail().contains("About"), "reconnect freezes percent and invalidates ETA");
        var review = BackgroundProgressGate.project("Review voices", 35, false, false, false, eta.snapshot(), 21000);
        check(review.detail().contains("review") && !review.detail().contains("About"), "review waits rather than guessing");
        check(BackgroundProgressGate.project("Training", 500, false, false, true, eta.snapshot(), 21000).terminal(), "failure is terminal");
        check(BackgroundProgressGate.project("Completed", 100, false, true, false, eta.snapshot(), 21000).terminal(), "completion retires");
        check(BackgroundProgressGate.project("Closing", 77, false, false, false, eta.snapshot(), 21000).terminal(), "cancel retires");
        check(BackgroundProgressGate.project("Connecting", -1, false, false, false, eta.snapshot(), 21000).indeterminate(), "connecting is indeterminate");
        check(BackgroundProgressGate.project("Training", 77, false, false, false, eta.snapshot(), 121000).detail().contains("Estimating"), "stale ETA removed in background");
        System.out.println("PASS " + passed + " background progress assertions");
    }
}
