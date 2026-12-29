package org.client.scrcpy.decoder;

import java.util.regex.Pattern;

/** One LAN connection. Only the output thread writes surfaceFrames and completes a probe. */
public final class DirectVideoStats {
    private static final long PERIOD_NS = 1_000_000_000L;
    private static final String PREFIX = "INFO: transport=LAN_DIRECT ";
    private static final Pattern SENDER = Pattern.compile("txBytes=\\d+ txFrames=\\d+ peakBytes=\\d+ peakFrames=\\d+"
            + " slowWriteMs=\\d+ maxWriteMs=\\d+ txDrops=\\d+ encFrames=\\d+ encBytes=\\d+ encKeys=\\d+"
            + " sentFrames=\\d+ sentKeys=\\d+ replacedKeys=\\d+ syncRequests=\\d+ encFps=\\d+ sndBufBytes=(?:-1|\\d+)");
    private static volatile SenderSample latest;
    private final long connectedNs = System.nanoTime();
    private long previousNs = Long.MIN_VALUE;
    private long maxGapNs;
    private long maxSubmitNs;
    private long maxBacklogUs;
    private long received;
    private long rejected;
    private long receivedKeys;
    private long rejectedKeys;
    private long oversized;
    private int largestOversize;
    private volatile long surfaceFrames;
    private volatile Probe probe;

    private static final class SenderSample {
        final long receivedNs = System.nanoTime();
        final String fields;

        SenderSample(String fields) {
            this.fields = fields;
        }
    }

    /** Only from the server process stdout already drained by the hosting app. */
    public static boolean consumeSenderLog(String line) {
        if (!line.startsWith(PREFIX + "txBytes=")) return false;
        if (line.length() <= 384) {
            String fields = line.substring(PREFIX.length());
            if (SENDER.matcher(fields).matches()) latest = new SenderSample(fields);
        }
        return true;
    }

    // Match just one input per reporting interval. Never hold a video buffer or wait for output.
    private static final class Probe {
        final long ptsUs;
        final long queuedNs = System.nanoTime();
        volatile long elapsedNs = -1;

        Probe(long ptsUs) {
            this.ptsUs = ptsUs;
        }
    }

    void onQueue(long ptsUs) {
        if (probe == null) probe = new Probe(ptsUs);
    }

    void onSurface(long ptsUs) {
        surfaceFrames++;
        Probe current = probe;
        if (current != null && current.ptsUs == ptsUs && current.elapsedNs < 0) {
            current.elapsedNs = System.nanoTime() - current.queuedNs;
        }
    }

    synchronized void onConfigure() {
        // The old output thread has stopped. PTS may restart on the new surface.
        probe = null;
        previousNs = Long.MIN_VALUE;
    }

    synchronized void onOversize(int size) {
        oversized++;
        largestOversize = Math.max(largestOversize, size);
    }

    public synchronized void record(long nowNs, long submitNs, boolean key, boolean refused, long backlogUs) {
        if (previousNs != Long.MIN_VALUE) maxGapNs = Math.max(maxGapNs, nowNs - previousNs);
        previousNs = nowNs;
        maxSubmitNs = Math.max(maxSubmitNs, submitNs);
        maxBacklogUs = Math.max(maxBacklogUs, backlogUs);
        received++;
        if (key) receivedKeys++;
        if (refused) rejected++;
        if (key && refused) rejectedKeys++;
    }

    public synchronized String report() {
        Probe sample = probe;
        long elapsed = sample == null ? -1 : sample.elapsedNs;
        SenderSample sender = latest;
        long ageNs = sender == null ? Long.MAX_VALUE : System.nanoTime() - sender.receivedNs;
        String tx = sender != null && sender.receivedNs - connectedNs >= 0 && ageNs < 3 * PERIOD_NS
                ? " txAgeMs=" + ageNs / 1_000_000 + " " + sender.fields : " txAgeMs=-1";
        String result = " received=" + received + " rejected=" + rejected + " surface=" + surfaceFrames
                + " maxGapMs=" + maxGapNs / 1_000_000 + " maxSubmitMs=" + maxSubmitNs / 1_000_000
                + " maxBacklogMs=" + maxBacklogUs / 1_000
                + " rxAgeMs=" + (previousNs == Long.MIN_VALUE ? -1 : (System.nanoTime() - previousNs) / 1_000_000)
                + " rxKeys=" + receivedKeys + " rejectedKeys=" + rejectedKeys
                + " oversize=" + oversized + " maxOversizeBytes=" + largestOversize
                + " queueToSurfaceMs=" + (elapsed < 0 ? -1 : elapsed / 1_000_000) + tx;
        maxGapNs = maxSubmitNs = maxBacklogUs = 0;
        probe = null;
        return result;
    }
}
