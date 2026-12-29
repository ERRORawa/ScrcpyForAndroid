package org.client.scrcpy.decoder;

/** Holds at most one decoded frame while checking for newer output without waiting. */
final class VideoOutput {
    interface Releaser {
        void release(int index, boolean render);
    }

    private final boolean latestOnly;
    private final Releaser releaser;
    private int pending = -1;

    VideoOutput(boolean latestOnly, Releaser releaser) {
        this.latestOnly = latestOnly;
        this.releaser = releaser;
    }

    long timeoutUs() {
        return pending < 0 ? 10_000 : 0;
    }

    void accept(int index, boolean frame, boolean end) {
        if (index >= 0) {
            if (frame) {
                releasePending(false);
                pending = index;
            } else {
                releaser.release(index, false);
            }
        }
        if (!latestOnly || index < 0 || end) {
            releasePending(true);
        }
    }

    void discard() {
        releasePending(false);
    }

    private void releasePending(boolean render) {
        if (pending >= 0) {
            int index = pending;
            pending = -1;
            releaser.release(index, render);
        }
    }
}
