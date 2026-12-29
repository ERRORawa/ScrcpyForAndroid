package org.client.scrcpy.control;

/**
 * Skips stale direct-LAN video without decoding frames with missing references.
 *
 * <p>The clock is based on the relative presentation timestamp and
 * {@link System#nanoTime()} supplied by the caller. A decoder input rejection
 * or an excessive accumulated backlog enters a key-frame recovery state. A
 * request is rate limited so a stalled encoder cannot be flooded.</p>
 */
public final class DirectFramePacer {
    public static final long DEFAULT_MAX_BACKLOG_US = 80_000L;
    public static final long DEFAULT_REQUEST_INTERVAL_NS = 300_000_000L;
    private static final long IDLE_GAP_US = 1_000_000L;
    private static final long MIN_RECOVERY_PLAY_NS = 150_000_000L;
    private static final long MAX_RECOVERY_PLAY_NS = 1_000_000_000L;

    private final long maxBacklogUs;
    private final long requestIntervalNs;
    private final boolean adaptive;

    private long lastPtsUs = Long.MIN_VALUE;
    private long lastArrivalNanos;
    private long basePtsUs;
    private long baseArrivalNanos;
    private long skewAllowanceUs;
    private long lastRequestNanos = Long.MIN_VALUE;
    private int unanswered;
    private boolean submittingKey;
    private long waitStartedNanos = Long.MIN_VALUE;
    private long playUntilNanos = Long.MIN_VALUE;
    private long lastKeyNanos = Long.MIN_VALUE;
    private long lastBacklogUs;
    private long recoveryFloorUs;
    private int lateFrames;
    private boolean waitingForKeyFrame;
    private long droppedFrames;
    private long backlogRecoveries;

    public DirectFramePacer() {
        this(DEFAULT_MAX_BACKLOG_US, DEFAULT_REQUEST_INTERVAL_NS, true);
    }

    /** ADB keeps every decodable frame, even after a long multiplexed audio write. */
    public static DirectFramePacer withoutBacklogLimit() {
        return new DirectFramePacer(Long.MAX_VALUE, DEFAULT_REQUEST_INTERVAL_NS);
    }

    /** An explicit budget is a hard cutoff, without the LAN jitter filter. */
    public DirectFramePacer(long maxBacklogUs, long requestIntervalNs) {
        this(maxBacklogUs, requestIntervalNs, false);
    }

    private DirectFramePacer(long maxBacklogUs, long requestIntervalNs, boolean adaptive) {
        if (maxBacklogUs < 0 || requestIntervalNs < 0) {
            throw new IllegalArgumentException("timing values must be non-negative");
        }
        this.maxBacklogUs = maxBacklogUs;
        this.requestIntervalNs = requestIntervalNs;
        this.adaptive = adaptive;
    }

    /**
     * Decides whether the frame can be submitted to the decoder. A non-key
     * frame is held while recovery is active, preserving codec dependencies.
     */
    public synchronized FrameDecision beforeDecode(long ptsUs, boolean keyFrame, long nowNanos) {
        boolean overloaded = observeArrival(ptsUs, nowNanos);
        submittingKey = keyFrame;
        if (waitingForKeyFrame && !keyFrame) {
            return waitDecision(nowNanos);
        }
        if (!keyFrame && overloaded) {
            backlogRecoveries++;
            recoveryFloorUs = lastBacklogUs;
            waitingForKeyFrame = true;
            return waitDecision(nowNanos);
        }
        return FrameDecision.decode(lastBacklogUs);
    }

    /**
     * Reports whether the decoder accepted the submitted frame. A rejected
     * frame is treated as a dependency recovery point and requests a key frame
     * with the same rate limit used for backlog recovery.
     */
    public synchronized FrameDecision afterDecode(long ptsUs, boolean keyFrame,
                                                   boolean accepted, long nowNanos) {
        submittingKey = false;
        if (keyFrame) unanswered = 0; // the encoder responded, even if the decoder refused it
        if (!accepted) {
            waitingForKeyFrame = true;
            return waitDecision(nowNanos);
        }
        if (lastPtsUs == Long.MIN_VALUE) {
            lastPtsUs = ptsUs;
            lastArrivalNanos = nowNanos;
            setBaseline(ptsUs, nowNanos);
        }
        if (keyFrame) lastKeyNanos = nowNanos;
        if (keyFrame && waitingForKeyFrame) {
            // A valid sync frame may still be queued in TCP. Preserve the clock.
            // Some codecs only emit periodic keys: after a slow recovery let
            // the new chain play for at least as long as we waited (up to 1 s).
            if (waitStartedNanos != Long.MIN_VALUE) {
                long waited = nowNanos - waitStartedNanos;
                playUntilNanos = nowNanos + Math.min(MAX_RECOVERY_PLAY_NS, Math.max(MIN_RECOVERY_PLAY_NS, waited));
                waitStartedNanos = Long.MIN_VALUE;
            }
            lateFrames = 0;
            waitingForKeyFrame = false;
        }
        return FrameDecision.deliver(lastBacklogUs);
    }

    public synchronized void reset() {
        resetClock();
        submittingKey = false;
        unanswered = 0;
        lastRequestNanos = Long.MIN_VALUE;
        waitingForKeyFrame = false;
    }

    /** A freshly configured decoder has no references for a dependent frame. */
    public synchronized void requireKeyFrame() {
        resetClock();
        unanswered = 0;
        waitingForKeyFrame = true;
    }

    public synchronized boolean isWaitingForKeyFrame() {
        return waitingForKeyFrame;
    }

    /** The control writer can retry while the video reader is blocked on a static screen. */
    public boolean retryKeyFrame(long nowNanos) {
        return retryKeyFrame(nowNanos, false);
    }

    /** Resume and surface requests may precede any new packet or decoder configuration. */
    public synchronized void onKeyFrameRequestSent(long nowNanos) {
        lastRequestNanos = nowNanos;
        if (adaptive && unanswered == 0) unanswered = 1;
    }

    public synchronized boolean retryKeyFrame(long nowNanos, boolean pendingSurface) {
        return needsRecovery(pendingSurface) && lastRequestNanos != Long.MIN_VALUE && claimRequest(nowNanos);
    }

    public synchronized boolean needsRecovery(boolean pendingSurface) {
        return (!adaptive || !submittingKey) && (waitingForKeyFrame || pendingSurface);
    }

    public synchronized long getBacklogUs() {
        return lastBacklogUs;
    }

    public synchronized long getDroppedFrames() {
        return droppedFrames;
    }

    public synchronized long getBacklogRecoveries() {
        return backlogRecoveries;
    }

    private void resetClock() {
        lastPtsUs = Long.MIN_VALUE;
        lastBacklogUs = 0L;
        recoveryFloorUs = 0L;
        waitStartedNanos = Long.MIN_VALUE;
        playUntilNanos = Long.MIN_VALUE;
        lastKeyNanos = Long.MIN_VALUE;
        lateFrames = 0;
    }

    private void setBaseline(long ptsUs, long nowNanos) {
        basePtsUs = ptsUs;
        baseArrivalNanos = nowNanos;
        skewAllowanceUs = 0;
    }

    /** Sample once per packet, including skipped frames, never again after codec input. */
    private boolean observeArrival(long ptsUs, long nowNanos) {
        if (lastPtsUs == Long.MIN_VALUE) {
            return false; // Clock starts at the first accepted frame.
        }
        long streamUs = ptsUs - lastPtsUs;
        long elapsedUs = (nowNanos - lastArrivalNanos) / 1_000L;
        if (streamUs <= 0 || elapsedUs < 0 || (streamUs >= IDLE_GAP_US && elapsedUs >= IDLE_GAP_US)) {
            // Timestamp restart or a real pause in capture. A network stall
            // alone must not reset the clock, nor can a clock reset restore refs.
            resetClock();
            return false;
        }
        lastPtsUs = ptsUs;
        lastArrivalNanos = nowNanos;

        if (!adaptive) {
            lastBacklogUs = Math.max(0L, lastBacklogUs + elapsedUs - streamUs);
            return lastBacklogUs > maxBacklogUs;
        }

        // Compare both clocks with the fastest observed path, even across a TCP
        // burst or a buffered I frame. Their origins are unrelated. Allow 1 ms/s
        // of skew, but never charge a network stall as clock drift.
        skewAllowanceUs += Math.min(streamUs, elapsedUs) / 1_000L;
        long elapsedSinceBaseUs = (nowNanos - baseArrivalNanos) / 1_000L;
        long lagUs = elapsedSinceBaseUs - (ptsUs - basePtsUs) - skewAllowanceUs;
        if (lagUs <= 0) setBaseline(ptsUs, nowNanos);
        lastBacklogUs = Math.max(0L, lagUs);

        // Do not repeatedly cut a stream that stayed at the same delay after
        // recovery. Re-arm as the queue drains or as it grows another 40 ms.
        recoveryFloorUs = Math.min(recoveryFloorUs, lastBacklogUs);
        long budgetUs = Math.max(maxBacklogUs, streamUs); // at least one low-fps frame
        boolean draining = elapsedUs < streamUs * 3 / 4;
        // Small deltas often arrive in a burst after a large key. While they
        // are catching up, requesting another expensive key repeats the stall.
        boolean drainingKey = draining && lastKeyNanos != Long.MIN_VALUE
                && nowNanos - lastKeyNanos < MIN_RECOVERY_PLAY_NS;
        if (lastBacklogUs < budgetUs || lastBacklogUs < recoveryFloorUs + maxBacklogUs / 2
                || drainingKey || (draining && lastBacklogUs < 3 * budgetUs)) {
            lateFrames = 0;
            return false;
        }
        // A single late packet never breaks the reference chain. Above 120 ms
        // two samples suffice, otherwise require three consecutive late frames.
        int required = lastBacklogUs >= budgetUs * 3 / 2 ? 2 : 3;
        return ++lateFrames >= required && requestDue(nowNanos)
                && (playUntilNanos == Long.MIN_VALUE || nowNanos - playUntilNanos >= 0);
    }

    private FrameDecision waitDecision(long nowNanos) {
        if (waitStartedNanos == Long.MIN_VALUE) {
            waitStartedNanos = nowNanos;
        }
        droppedFrames++;
        return FrameDecision.waitForKeyFrame(lastBacklogUs, claimRequest(nowNanos));
    }

    private boolean requestDue(long nowNanos) {
        long interval = adaptive ? requestIntervalNs << Math.max(0, unanswered - 1) : requestIntervalNs;
        return lastRequestNanos == Long.MIN_VALUE
                || nowNanos - lastRequestNanos >= interval;
    }

    private boolean claimRequest(long nowNanos) {
        boolean request = requestDue(nowNanos);
        if (request) {
            lastRequestNanos = nowNanos;
            if (adaptive) unanswered = Math.min(4, unanswered + 1);
        }
        return request;
    }

    public static final class FrameDecision {
        public enum Action {
            DECODE,
            DELIVER,
            WAIT_FOR_KEYFRAME
        }

        private final Action action;
        private final long backlogUs;
        private final boolean requestKeyFrame;

        private FrameDecision(Action action, long backlogUs, boolean requestKeyFrame) {
            this.action = action;
            this.backlogUs = backlogUs;
            this.requestKeyFrame = requestKeyFrame;
        }

        private static FrameDecision decode(long backlogUs) {
            return new FrameDecision(Action.DECODE, backlogUs, false);
        }

        private static FrameDecision deliver(long backlogUs) {
            return new FrameDecision(Action.DELIVER, backlogUs, false);
        }

        private static FrameDecision waitForKeyFrame(long backlogUs, boolean request) {
            return new FrameDecision(Action.WAIT_FOR_KEYFRAME, backlogUs, request);
        }

        public Action getAction() {
            return action;
        }

        public long getBacklogUs() {
            return backlogUs;
        }

        public boolean shouldRequestKeyFrame() {
            return requestKeyFrame;
        }
    }
}
