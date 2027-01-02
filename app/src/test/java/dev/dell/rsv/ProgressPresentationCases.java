package dev.dell.rsv;

public final class ProgressPresentationCases {
    private static int passed;
    private static void check(boolean value, String description) {
        if (!value) throw new AssertionError(description);
        passed++;
    }
    private static String stage(int epoch) { return "Training Example (1/2) · epoch " + epoch + "/20"; }
    private static void sample(ProgressEta eta, int epoch, long server, long received) {
        eta.observe(stage(epoch), server, received);
    }
    public static void main(String[] args) {
        ProgressEta eta = new ProgressEta();
        eta.observe("Separating vocals", 100000, 1000);
        check(eta.snapshot().caption(1000).equals("Estimating…"), "milestone percentage is not elapsed work");
        sample(eta, 1, 100000, 1000);
        sample(eta, 2, 110000, 11000);
        check(eta.snapshot().caption(11000).equals("Estimating…"), "two samples insufficient");
        sample(eta, 3, 120000, 21000);
        check(eta.snapshot().caption(21000).equals("About 3 min left"), "17 epochs * 10 seconds, rounded up minutes");
        check(eta.snapshot().caption(81000).equals("About 2 min left"), "monotonic elapsed countdown");
        check(eta.snapshot().caption(121000).equals("Estimating…"), "stalled estimate disappears");
        sample(eta, 3, 121000, 22000);
        check(eta.snapshot().caption(121000).equals("Estimating…"), "duplicate epoch does not refresh lease");
        eta.observe("Training Other (2/2)", 122000, 23000);
        check(eta.snapshot().caption(23000).equals("Estimating…"), "new voice reset");
        eta.reset();
        sample(eta, 1, 200000, 1000);
        sample(eta, 2, 210000, 1001);
        sample(eta, 3, 220000, 1002);
        check(eta.snapshot().caption(1002).equals("Estimating…"), "burst replay cannot invent speed");
        sample(eta, 4, 230000, 11002);
        sample(eta, 5, 240000, 21002);
        check(eta.snapshot().caption(21002).equals("About 3 min left"), "live samples after replay");
        sample(eta, 6, 239000, 31002);
        check(eta.snapshot().caption(31002).equals("Estimating…"), "worker clock rollback");
        eta.reset();
        sample(eta, 1, 100000, 1000); sample(eta, 2, 110000, 11000); sample(eta, 3, 120000, 21000);
        sample(eta, 4, 140000, 41000);
        check(eta.snapshot().caption(41000).equals("About 4 min left"), "smoothed slowdown");
        check(eta.snapshot().caption(40000).equals("Estimating…"), "local clock rollback");
        eta.observe("Training Example (1/2) · epoch 20/20", 150000, 51000);
        check(eta.snapshot().caption(51000).equals("Estimating…"), "final epoch packaging has no ETA");
        eta.reset();
        sample(eta, 1, 100000, 1000); sample(eta, 2, 110000, 11000); sample(eta, 3, 120000, 21000);
        eta.reset();
        check(eta.snapshot().caption(21000).equals("Estimating…"), "hide/reconnect/review reset");
        eta.observe("Training Example (3/2) · epoch 1/20", 100000, 1000);
        check(eta.snapshot().caption(1000).equals("Estimating…"), "malformed voice range");
        LogTailPolicy tail = new LogTailPolicy();
        check(tail.following() && tail.shouldAnchor(false, 1), "new log follows latest");
        tail.scrollChanged(true, true);
        check(!tail.following() && !tail.shouldAnchor(true, 100), "gesture suspends live follow");
        tail.scrollChanged(false, false);
        check(!tail.shouldAnchor(false, 5000), "incoming bounded logs do not yank history");
        tail.scrollChanged(true, false);
        tail.scrollChanged(false, true);
        check(tail.following(), "manual return to bottom resumes follow");
        tail.scrollChanged(true, false);tail.scrollChanged(false, false);
        tail.jumpToLive();
        check(tail.shouldAnchor(false, 5000), "explicit Jump to live resumes follow");
        check(!tail.shouldAnchor(true, 5000), "never interrupt manual fling for incoming line");
        check(!tail.shouldAnchor(false, 0), "empty log does not scroll");
        tail.scrollChanged(true, false);tail.scrollChanged(false, false);
        tail.reset();
        check(tail.following(), "new job/view resets sensible live position");
        tail.scrollChanged(true,false);
        tail.paneDetached();tail.scrollChanged(false,true);
        check(!tail.following(), "pane reopened at tail must preserve interrupted manual pause");
        tail.paneDetached();tail.scrollChanged(false,false);
        check(!tail.shouldAnchor(false,5000), "summary/full/queue switches never resume follow");
        tail.jumpToLive();check(tail.shouldAnchor(false,5000),"user explicit jump still resumes after pane switch");
        System.out.println("PASS " + passed + " progress ETA and live-tail assertions");
    }
}
