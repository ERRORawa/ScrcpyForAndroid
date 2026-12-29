package org.client.scrcpy.control;

import org.client.scrcpy.control.ControlEventQueue.Event;
import org.client.scrcpy.control.DirectFramePacer.FrameDecision;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ControlBackpressureTest {
    private static Event touch(int action, int pointer) {
        return Event.control(new byte[]{(byte) action}, action, pointer);
    }

    @Test(timeout = 2000)
    public void stalledWriterShedsMovesWithoutBlockingTapsOrRecovery() throws Exception {
        ControlEventQueue queue = new ControlEventQueue(4);
        DirectFramePacer pacer = new DirectFramePacer(100, 300);
        assertTrue(queue.offer(touch(0, 0)));
        for (int i = 0; i < 1000; ++i) {
            assertTrue(queue.offer(touch(2, i % 2)));
        }
        assertEquals(4, queue.size());
        assertTrue(pacer.afterDecode(0, true, false, 0).shouldRequestKeyFrame());
        assertTrue(queue.offer(Event.keyFrameRequest()));
        assertTrue(queue.offer(touch(1, 0)));
        for (int i = 1; i <= 1000; ++i) {
            assertTrue(queue.offer(touch(0, i)));
            assertTrue(queue.offer(touch(1, i)));
        }
        assertFalse(queue.offer(touch(2, 0)));
        assertTrue(pacer.retryKeyFrame(300));
        assertTrue(queue.offer(Event.keyFrameRequest()));
        assertEquals(0, queue.take().getAction());
        assertEquals(Event.Kind.KEY_FRAME_REQUEST, queue.take().getKind());
        assertEquals(1, queue.take().getAction());
        for (int i = 1; i <= 1000; ++i) {
            Event down = queue.take();
            Event up = queue.take();
            assertEquals(0, down.getAction());
            assertEquals(1, up.getAction());
            assertEquals(i, down.getPointerId());
            assertEquals(i, up.getPointerId());
        }
        assertEquals(0, queue.size());
    }

    @Test(timeout = 2000)
    public void idleWriterAndMediaReaderShareOneRetryInterval() throws Exception {
        ControlEventQueue queue = new ControlEventQueue(1);
        DirectFramePacer pacer = new DirectFramePacer(100, 300);
        assertTrue(pacer.afterDecode(0, false, false, 0).shouldRequestKeyFrame());
        assertFalse(pacer.afterDecode(1, true, false, 100).shouldRequestKeyFrame());
        assertNull(queue.take(1_000_000)); // no more frames or input while the screen is idle
        assertFalse(pacer.retryKeyFrame(299));
        assertTrue(pacer.retryKeyFrame(300));
        assertFalse(pacer.beforeDecode(2, false, 301).shouldRequestKeyFrame());
        pacer.afterDecode(3, true, true, 302);
        assertFalse(pacer.retryKeyFrame(700));
        pacer.reset();
        assertFalse(pacer.retryKeyFrame(1000));
    }

    @Test
    public void mixedStreamKeepsLateFramesButWaitsForSyncAfterReconfigure() {
        DirectFramePacer pacer = DirectFramePacer.withoutBacklogLimit();
        pacer.afterDecode(0, true, true, 0);
        assertEquals(FrameDecision.Action.DECODE, pacer.beforeDecode(10, false, 2_000_000_000L).getAction());
        pacer.requireKeyFrame();
        FrameDecision missing = pacer.beforeDecode(20, false, 2_000_000_001L);
        assertTrue(missing.shouldRequestKeyFrame());
        assertEquals(FrameDecision.Action.WAIT_FOR_KEYFRAME, missing.getAction());
        pacer.afterDecode(30, true, true, 2_000_000_002L);
        assertFalse(pacer.isWaitingForKeyFrame());
    }
}
