package org.client.scrcpy.control;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class ControlEventQueueTest {
    @Test
    public void mergesOnlyAdjacentMovesOfTheSamePointer() throws Exception {
        ControlEventQueue queue = new ControlEventQueue(8);
        assertTrue(queue.enqueue(ControlEventQueue.Event.control(new byte[]{1}, 2, 3)));
        assertTrue(queue.enqueue(ControlEventQueue.Event.control(new byte[]{2}, 2, 3)));
        assertEquals(1, queue.size());
        assertEquals(2, queue.take().getPayload()[0]);

        assertTrue(queue.enqueue(ControlEventQueue.Event.control(new byte[]{3}, 2, 3)));
        assertTrue(queue.enqueue(ControlEventQueue.Event.control(new byte[]{4}, 2, 4)));
        assertTrue(queue.enqueue(ControlEventQueue.Event.control(new byte[]{5}, 2, 3)));
        assertEquals(3, queue.size());
        assertEquals(3, queue.take().getPayload()[0]);
        assertEquals(4, queue.take().getPayload()[0]);
        assertEquals(5, queue.take().getPayload()[0]);
    }

    @Test
    public void downUpAndCommandsAreOrderingBarriers() throws Exception {
        ControlEventQueue queue = new ControlEventQueue(4);
        queue.enqueue(ControlEventQueue.Event.control(new byte[]{1}, 0, 7));
        queue.enqueue(ControlEventQueue.Event.control(new byte[]{2}, 2, 7));
        queue.enqueue(ControlEventQueue.Event.keyFrameRequest());
        queue.enqueue(ControlEventQueue.Event.control(new byte[]{3}, 1, 7));

        assertEquals(0, queue.take().getAction());
        assertEquals(2, queue.take().getAction());
        assertEquals(ControlEventQueue.Event.Kind.KEY_FRAME_REQUEST, queue.take().getKind());
        assertEquals(1, queue.take().getAction());
    }

    @Test
    public void closeWakesAWaitingConsumer() throws Exception {
        ControlEventQueue queue = new ControlEventQueue(1);
        final ControlEventQueue.Event[] result = new ControlEventQueue.Event[1];
        Thread consumer = new Thread(() -> {
            try {
                result[0] = queue.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        consumer.start();
        Thread.sleep(20);
        queue.close();
        consumer.join(1000);
        assertFalse(consumer.isAlive());
        assertEquals(null, result[0]);
        assertNotNull(queue);
    }

    @Test
    public void closeWakesAProducerBlockedByBacklog() throws Exception {
        ControlEventQueue queue = new ControlEventQueue(1);
        queue.enqueue(ControlEventQueue.Event.control(new byte[]{1}, 0, 1));
        final boolean[] result = new boolean[1];
        Thread producer = new Thread(() -> result[0] = queue.enqueue(
                ControlEventQueue.Event.control(new byte[]{2}, 0, 1)));
        producer.start();
        Thread.sleep(20);
        queue.close();
        producer.join(1000);
        assertFalse(producer.isAlive());
        assertFalse(result[0]);
    }
}
