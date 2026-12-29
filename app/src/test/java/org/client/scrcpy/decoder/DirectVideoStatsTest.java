package org.client.scrcpy.decoder;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DirectVideoStatsTest {
    private static final String SENDER = "INFO: transport=LAN_DIRECT txBytes=123 txFrames=1 peakBytes=234 peakFrames=2"
            + " slowWriteMs=99 maxWriteMs=47 txDrops=2 encFrames=10 encBytes=999 encKeys=2"
            + " sentFrames=8 sentKeys=2 replacedKeys=0 syncRequests=1 encFps=10 sndBufBytes=65536";

    @Test
    public void onlyFixedNumericFieldsJoinCurrentConnectionOncePerSecond() {
        DirectVideoStats stats = new DirectVideoStats();
        assertFalse(DirectVideoStats.consumeSenderLog("INFO: Video encoder started"));
        assertTrue(DirectVideoStats.consumeSenderLog(SENDER));
        assertTrue(DirectVideoStats.consumeSenderLog(SENDER + " unexpected"));
        stats.record(0, 1_000, true, false, 0);
        stats.onOversize(500_000);
        stats.record(500_000_000, 5_000_000, true, true, 480_000);
        stats.record(999_999_999, 0, false, false, 20_000);
        stats.record(1_000_000_000, 0, false, false, 0);
        String first = stats.report();
        assertTrue(first.contains("received=4 rejected=1 surface=0 maxGapMs=500 maxSubmitMs=5 maxBacklogMs=480"));
        assertTrue(first.contains("rxKeys=2 rejectedKeys=1 oversize=1 maxOversizeBytes=500000"));
        assertTrue(first.endsWith(SENDER.substring(SENDER.indexOf("txBytes="))));
        stats.record(1_100_000_000, 0, false, false, 0);
        stats.record(2_000_000_000, 0, false, false, 0);
        assertTrue(stats.report().contains("received=6 rejected=1 surface=0 maxGapMs=900 maxSubmitMs=0 maxBacklogMs=0"));
        DirectVideoStats next = new DirectVideoStats();
        assertTrue(DirectVideoStats.consumeSenderLog(SENDER.replace("txBytes=123", "txBytes=invalid")));
        assertTrue(next.report().contains("txAgeMs=-1"));
    }

    @Test
    public void probeRequiresMatchingRenderedPtsAndIsInvalidatedBySurfaceChange() {
        DirectVideoStats stats = new DirectVideoStats();
        stats.onQueue(10);
        stats.onQueue(20);
        stats.onSurface(20);
        assertTrue(stats.report().contains("queueToSurfaceMs=-1"));
        stats.onQueue(30);
        stats.onSurface(30);
        assertFalse(stats.report().contains("queueToSurfaceMs=-1"));
        stats.onQueue(40);
        stats.onConfigure();
        stats.onSurface(40);
        String summary = stats.report();
        assertTrue(summary.contains("surface=3"));
        assertTrue(summary.contains("queueToSurfaceMs=-1"));
    }
}
