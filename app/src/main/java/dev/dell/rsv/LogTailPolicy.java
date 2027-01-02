package dev.dell.rsv;

/** Scroll decisions are independent of list size or a particular UI toolkit. */
public final class LogTailPolicy {
    private boolean following = true, wasScrolling;
    public boolean following() { return following; }
    public void scrollChanged(boolean scrolling, boolean atTail) {
        if (scrolling) following = false;
        else if (wasScrolling) following = atTail;
        wasScrolling = scrolling;
    }
    public boolean shouldAnchor(boolean scrolling, int count) {
        return following && !scrolling && count > 0;
    }
    /** Pane/mode switch preserves a user pause, but an interrupted gesture cannot re-enable follow. */
    public void paneDetached() { wasScrolling = false; }
    public void jumpToLive() { following = true; wasScrolling = false; }
    public void reset() { following = true; wasScrolling = false; }
}
