package org.client.scrcpy.control;

import org.client.scrcpy.control.DirectFramePacer.FrameDecision;
import org.junit.Test;

import static org.client.scrcpy.control.DirectFramePacer.FrameDecision.Action.DECODE;
import static org.client.scrcpy.control.DirectFramePacer.FrameDecision.Action.WAIT_FOR_KEYFRAME;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DirectFramePacerTest {
    @Test
    public void decoderRejectionWaitsForKeyFrameAndRequestsAtMostAtInterval() {
        DirectFramePacer pacer = new DirectFramePacer(750_000L, 300_000_000L);
        assertEquals(DirectFramePacer.FrameDecision.Action.DECODE,
                pacer.beforeDecode(0, true, 0).getAction());
        DirectFramePacer.FrameDecision rejected = pacer.afterDecode(0, true, false, 0);
        assertTrue(rejected.shouldRequestKeyFrame());
        assertEquals(DirectFramePacer.FrameDecision.Action.WAIT_FOR_KEYFRAME,
                pacer.beforeDecode(10_000, false, 100_000_000L).getAction());
        assertFalse(pacer.beforeDecode(20_000, false, 200_000_000L).shouldRequestKeyFrame());
        assertTrue(pacer.beforeDecode(30_000, false, 300_000_000L).shouldRequestKeyFrame());
    }

    @Test
    public void keyFrameResetsRecoveryBaseline() {
        DirectFramePacer pacer = new DirectFramePacer(100L, 1_000L);
        pacer.beforeDecode(0, true, 0);
        pacer.afterDecode(0, true, false, 0);
        DirectFramePacer.FrameDecision keyFrame = pacer.beforeDecode(1_000, true, 10_000L);
        assertEquals(DirectFramePacer.FrameDecision.Action.DECODE, keyFrame.getAction());
        pacer.afterDecode(1_000, true, true, 10_000L);
        assertFalse(pacer.isWaitingForKeyFrame());
        assertEquals(0L, pacer.getBacklogUs());
    }

    @Test
    public void excessiveRelativeBacklogStartsRecoveryAtAFrameBoundary() {
        DirectFramePacer pacer = new DirectFramePacer(100L, 100L);
        pacer.beforeDecode(0, true, 0);
        pacer.afterDecode(0, true, true, 0);
        DirectFramePacer.FrameDecision stale = pacer.beforeDecode(1, false, 1_000_000L);
        assertEquals(DirectFramePacer.FrameDecision.Action.WAIT_FOR_KEYFRAME, stale.getAction());
        assertTrue(stale.shouldRequestKeyFrame());
    }

    // The two devices have unrelated clock origins. Only differences are meaningful.
    private static FrameDecision frame(DirectFramePacer pacer, long ptsUs, boolean key, long arrivalUs) {
        long pts = 3_600_000_000L + ptsUs;
        long now = (700_000_000L + arrivalUs) * 1_000L;
        FrameDecision gate = pacer.beforeDecode(pts, key, now);
        if (key) {
            assertEquals(DECODE, gate.getAction());
        }
        if (gate.getAction() == DECODE) {
            assertFalse(gate.shouldRequestKeyFrame());
            assertEquals(FrameDecision.Action.DELIVER, pacer.afterDecode(pts, key, true, now).getAction());
        }
        return gate;
    }

    @Test
    public void sceneChangesCutGrowingQueuesAt60And30FpsThenResumeImmediatelyAtFreshKey() {
        sceneChange(16_667, 6_000);
        sceneChange(33_333, 12_000);
    }

    private static void sceneChange(int periodUs, int excessUs) {
        DirectFramePacer pacer = new DirectFramePacer();
        pacer.requireKeyFrame();
        for (int i = -10; i <= 0; i++) {
            assertEquals(DECODE, frame(pacer, i * periodUs, i == -10, i * periodUs).getAction());
        }
        for (int i = 1; i <= 30; i++) {
            long pts = i * periodUs;
            long extra = i * excessUs;
            FrameDecision decision = frame(pacer, pts, false, pts + extra);
            if (decision.getAction() == WAIT_FOR_KEYFRAME) {
                assertTrue(extra >= 80_000 && extra <= 120_000);
                assertTrue(decision.shouldRequestKeyFrame());
                // A timely P frame still depends on the one we discarded.
                pts += extra + periodUs;
                assertEquals(WAIT_FOR_KEYFRAME, frame(pacer, pts, false, pts).getAction());
                assertEquals(0, pacer.getBacklogUs());
                frame(pacer, pts + periodUs, true, pts + periodUs);
                assertEquals(DECODE, frame(pacer, pts + 2 * periodUs, false, pts + 2 * periodUs).getAction());
                assertFalse(pacer.isWaitingForKeyFrame());
                assertEquals(2, pacer.getDroppedFrames());
                assertEquals(1, pacer.getBacklogRecoveries());
                return;
            }
        }
        throw new AssertionError("growing queue never triggered recovery");
    }

    @Test
    public void shortStallAndRapidDrainDoNotBreakReferences() {
        for (int period : new int[]{16_667, 33_333}) {
            DirectFramePacer pacer = new DirectFramePacer();
            frame(pacer, 0, true, 0);
            for (int i = 1; i < 25; ++i) {
                long arrival = Math.max(i * period, period + 190_000 + (i - 1) * 1_000);
                assertEquals(DECODE, frame(pacer, i * period, false, arrival).getAction());
            }
            assertEquals(0, pacer.getBacklogUs());
            assertEquals(0, pacer.getDroppedFrames());
        }
    }

    @Test
    public void largePeriodicKeysFollowedByFastDeltasDoNotStartAnotherRecovery() {
        DirectFramePacer pacer = new DirectFramePacer();
        frame(pacer, 0, true, 0);
        for (int i = 1; i <= 50; i++) {
            long pts = i * 20_000L;
            long arrival = Math.max(pts, 335_000L + (i - 1) * 3_000L);
            assertEquals(DECODE, frame(pacer, pts, i == 1, arrival).getAction());
        }
        assertEquals(0L, pacer.getBacklogUs());
        assertEquals(0L, pacer.getBacklogRecoveries());
    }

    @Test
    public void surfaceRequestCanRetryBeforeAnyPacketArrivesAndStopsAfterReconfiguration() {
        DirectFramePacer pacer = new DirectFramePacer();
        assertFalse(pacer.retryKeyFrame(0L, true));
        pacer.onKeyFrameRequestSent(0L);
        assertFalse(pacer.retryKeyFrame(299_999_999L, true));
        assertTrue(pacer.retryKeyFrame(300_000_000L, true));
        pacer.requireKeyFrame();
        assertFalse(pacer.beforeDecode(0, false, 310_000_000L).shouldRequestKeyFrame());
        pacer.afterDecode(1, true, true, 320_000_000L);
        assertFalse(pacer.retryKeyFrame(610_000_000L, false));
    }

    @Test
    public void staleSyncFramesPreserveDelayAndAStableQueueDoesNotForceKeyOnlyPlayback() {
        DirectFramePacer pacer = new DirectFramePacer();
        frame(pacer, 0, true, 0);
        // The first delayed sample is itself a keyframe, already buffered by TCP.
        frame(pacer, 20_000, true, 180_000);
        assertTrue(frame(pacer, 40_000, false, 200_000).shouldRequestKeyFrame());
        for (int i = 3; i <= 50; ++i) {
            long pts = i * 20_000;
            assertEquals(DECODE, frame(pacer, pts, i % 3 == 0, pts + 160_000).getAction());
            assertTrue(pacer.getBacklogUs() > 155_000);
        }
        // A new burst grows an already late stream. Its extra 50 ms in isolation
        // would be invisible if any of those sync frames had reset the baseline.
        frame(pacer, 1_020_000, true, 1_230_000);
        assertTrue(frame(pacer, 1_040_000, false, 1_250_000).shouldRequestKeyFrame());
        assertEquals(2, pacer.getBacklogRecoveries());
    }

    @Test
    public void sustainedOverloadWithFrequentOrSparseKeysNeverLeaksDependenciesOrFloodsRequests() {
        for (int keyInterval : new int[]{3, 15, 60}) {
            DirectFramePacer pacer = new DirectFramePacer();
            boolean missing = false;
            long lastRequest = -1_000_000L;
            int played = 0;
            for (int i = 0; i <= 240; ++i) {
                boolean key = i % keyInterval == 0;
                long arrival = i * 22_667L;
                FrameDecision gate = frame(pacer, i * 16_667L, key, arrival);
                if (gate.shouldRequestKeyFrame()) {
                    assertTrue(arrival - lastRequest >= 300_000);
                    lastRequest = arrival;
                }
                if (gate.getAction() == DECODE) {
                    assertTrue(key || !missing);
                    missing = false;
                    played++;
                } else {
                    assertFalse(key);
                    missing = true;
                }
            }
            assertTrue(played > 100);
            assertTrue(pacer.getBacklogRecoveries() >= 2);
            assertEquals(241 - played, pacer.getDroppedFrames());
        }
    }

    @Test
    public void slowKeyFrameResponseAllowsProportionalPlayoutBeforeNextCut() {
        DirectFramePacer pacer = new DirectFramePacer();
        frame(pacer, 0, true, 0);
        frame(pacer, 20_000, false, 170_000);
        assertTrue(frame(pacer, 40_000, false, 190_000).shouldRequestKeyFrame());
        // An encoder ignoring the request returns its next periodic key 700 ms later.
        frame(pacer, 640_000, true, 890_000);
        for (int i = 1; i < 35; ++i) {
            assertEquals(DECODE, frame(pacer, 640_000 + i * 20_000, false, 890_000 + i * 20_000).getAction());
        }
        assertTrue(frame(pacer, 1_340_000, false, 1_590_000).shouldRequestKeyFrame());
    }

    @Test
    public void staticScreenRetryAndDecoderRejectionShareTheBacklogRequestBudget() {
        DirectFramePacer pacer = new DirectFramePacer();
        frame(pacer, 0, true, 0);
        assertEquals(DECODE, frame(pacer, 20_000, false, 165_000).getAction());
        assertTrue(frame(pacer, 40_000, false, 185_000).shouldRequestKeyFrame());
        long firstRequest = 700_185_000_000L;
        assertFalse(pacer.retryKeyFrame(firstRequest + 299_999_999));
        assertTrue(pacer.retryKeyFrame(firstRequest + 300_000_000));
        long key = 3_600_360_000L;
        long now = firstRequest + 320_000_000;
        assertEquals(DECODE, pacer.beforeDecode(key, true, now).getAction());
        assertFalse(pacer.afterDecode(key, true, false, now).shouldRequestKeyFrame());
        assertEquals(WAIT_FOR_KEYFRAME, frame(pacer, 380_000, false, 525_000).getAction());
        assertTrue(pacer.retryKeyFrame(firstRequest + 600_000_000));
        frame(pacer, 800_000, true, 800_000);
        assertFalse(pacer.retryKeyFrame(firstRequest + 900_000_000));
        assertEquals(0, pacer.getBacklogUs());
    }

    @Test
    public void lowFrameRatesLongStillScreensAndClockSkewStayLive() {
        DirectFramePacer pacer = new DirectFramePacer();
        frame(pacer, 0, true, 0);
        for (int i = 1; i <= 20; i++) {
            long pts = i * 200_000L;
            assertEquals(DECODE, frame(pacer, pts, false, pts + 130_000).getAction());
        }
        assertEquals(DECODE, frame(pacer, 20_000_000, false, 20_800_000).getAction());
        assertEquals(0, pacer.getBacklogUs());
        for (int i = 1; i <= 12_000; ++i) {
            long pts = 20_000_000 + i * 16_667L;
            assertEquals(DECODE, frame(pacer, pts, i % 60 == 0, pts + 800_000 + i * 10L).getAction());
        }
        assertEquals(0, pacer.getDroppedFrames());
    }

    @Test
    public void timestampRestartCannotRepairMissingReferencesAndReconfigureStartsFresh() {
        DirectFramePacer pacer = new DirectFramePacer();
        frame(pacer, 0, true, 0);
        frame(pacer, 20_000, false, 1_220_000);
        assertTrue(frame(pacer, 40_000, false, 1_240_000).shouldRequestKeyFrame());
        assertEquals(WAIT_FOR_KEYFRAME, frame(pacer, 0, false, 1_260_000).getAction());
        frame(pacer, 20_000, true, 1_280_000);
        assertEquals(0, pacer.getBacklogUs());
        pacer.requireKeyFrame(); // resume / surface change
        assertEquals(WAIT_FOR_KEYFRAME, frame(pacer, 40_000, false, 3_000_000).getAction());
        frame(pacer, 60_000, true, 3_020_000);
        assertEquals(0, pacer.getBacklogUs());
        pacer.reset(); // CONFIG on rotation
        pacer.requireKeyFrame();
        frame(pacer, 0, true, 5_000_000);
        assertEquals(DECODE, frame(pacer, 20_000, false, 5_020_000).getAction());
        assertEquals(1, pacer.getBacklogRecoveries()); // connection totals survive CONFIG
    }

    @Test
    public void forwardedVideoDoesNotCutEvenWithSecondsOfBacklog() {
        DirectFramePacer pacer = DirectFramePacer.withoutBacklogLimit();
        pacer.requireKeyFrame();
        for (int i = 0; i <= 100; i++) {
            assertEquals(DECODE, frame(pacer, i * 16_667L, i % 30 == 0, i * 80_000L).getAction());
        }
        assertEquals(0, pacer.getDroppedFrames());
        assertEquals(0, pacer.getBacklogRecoveries());
    }

    @Test
    public void unansweredRequestsBackOffUntilAKeyArrivesEvenWithNoPackets() {
        DirectFramePacer pacer = new DirectFramePacer();
        assertTrue(pacer.afterDecode(0, false, false, 0).shouldRequestKeyFrame());
        for (int ms : new int[]{300, 900, 2100, 4500, 6900}) {
            long ns = ms * 1_000_000L;
            assertFalse(pacer.retryKeyFrame(ns - 1));
            assertTrue(pacer.retryKeyFrame(ns));
            pacer.onKeyFrameRequestSent(ns);
        }
        assertEquals(DECODE, pacer.beforeDecode(7_000_000L, true, 7_000_000_000L).getAction());
        assertFalse(pacer.retryKeyFrame(10_000_000_000L)); // codec reconfiguration in progress
        pacer.afterDecode(7_000_000L, true, true, 10_000_000_001L);
        assertFalse(pacer.retryKeyFrame(11_000_000_000L));
        assertTrue(pacer.afterDecode(8_000_000L, false, false, 11_000_000_001L).shouldRequestKeyFrame());
        assertTrue(pacer.retryKeyFrame(11_300_000_001L));
    }

    @Test
    public void burstKeepsAbsoluteLagUntilPtsCatchesUpOrAFreshKeyArrives() {
        for (int stall : new int[]{200_000, 500_000}) {
            for (boolean keyFirst : new boolean[]{false, true}) {
                DirectFramePacer pacer = new DirectFramePacer();
                frame(pacer, 0, true, 0);
                for (int i = 1; i <= 40; i++) {
                    long pts = i * 20_000L;
                    long arrival = Math.max(pts, 20_000 + stall + (i - 1) * 1_000L);
                    FrameDecision gate = frame(pacer, pts, keyFirst && i == 1, arrival);
                    assertEquals(arrival - pts, gate.getBacklogUs(), 100);
                    if (stall == 500_000 && !keyFirst && i >= 2) {
                        assertEquals(WAIT_FOR_KEYFRAME, gate.getAction());
                        assertEquals(i == 2, gate.shouldRequestKeyFrame());
                    } else {
                        assertEquals(DECODE, gate.getAction());
                    }
                }
                assertEquals(stall == 500_000 && !keyFirst ? 1 : 0, pacer.getBacklogRecoveries());
                frame(pacer, 820_000, true, 820_000);
                assertEquals(DECODE, frame(pacer, 840_000, false, 840_000).getAction());
                assertEquals(0, pacer.getBacklogUs());
            }
        }
    }

    @Test
    public void partialBurstLeaving130MsBehindRequestsSyncOnceAndPreservesReferences() {
        for (int stall : new int[]{200_000, 500_000}) {
            DirectFramePacer pacer = new DirectFramePacer();
            frame(pacer, 0, true, 0);
            int requests = 0;
            for (int i = 1; i <= 25; ++i) {
                long pts = i * 20_000L;
                long arrival = Math.max(pts + 130_000, 20_000 + stall + (i - 1) * 1_000L);
                FrameDecision gate = frame(pacer, pts, i == 1, arrival);
                if (gate.shouldRequestKeyFrame()) requests++;
                if (requests > 0) assertEquals(WAIT_FOR_KEYFRAME, gate.getAction());
            }
            assertEquals(1, pacer.getBacklogRecoveries());
            assertTrue(requests >= 1 && requests <= 2); // retry after 300 ms
            assertEquals(130_000, pacer.getBacklogUs(), 500);
            frame(pacer, 660_000, true, 660_000);
            assertEquals(DECODE, frame(pacer, 680_000, false, 680_000).getAction());
            assertEquals(0, pacer.getBacklogUs());
        }
    }

    @Test
    public void jitterAndStaticScreenDoNotAccumulateDelayAcrossPauseRotationAndReconnect() {
        for (int connection = 0; connection < 2; connection++) {
            DirectFramePacer pacer = new DirectFramePacer();
            long start = connection * 90_000_000L;
            for (int orientation = 0; orientation < 2; orientation++) {
                pacer.reset();
                pacer.requireKeyFrame();
                frame(pacer, 0, true, start);
                // A 60 ms sawtooth followed by a burst. Never exceed the budget.
                for (int i = 1; i <= 1000; ++i) {
                    long pts = 20_000L * i;
                    long jitter = Math.min(i % 10 * 10_000L, (10 - i % 10) * 15_000L);
                    assertEquals(DECODE, frame(pacer, pts, i % 50 == 0, start + pts + jitter).getAction());
                }
                frame(pacer, 25_000_000, false, start + 25_600_000);
                assertEquals(0, pacer.getBacklogUs());
                pacer.requireKeyFrame(); // resume
                assertEquals(WAIT_FOR_KEYFRAME, frame(pacer, 25_010_000, false, start + 30_000_000).getAction());
                frame(pacer, 0, true, start + 30_020_000);
                assertEquals(0, pacer.getBacklogUs());
                start += 40_000_000L;
            }
            assertEquals(2, pacer.getDroppedFrames());
            assertEquals(0, pacer.getBacklogRecoveries());
        }
    }
}
