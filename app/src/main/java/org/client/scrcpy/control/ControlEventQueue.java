package org.client.scrcpy.control;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;

/**
 * An ordered queue for all packets sent to the remote control socket.
 *
 * <p>Touch MOVE events are the only events that may be coalesced. Coalescing is
 * limited to the queue tail and to the same pointer, so a DOWN, UP, key event,
 * command, or another pointer always remains an ordering barrier.</p>
 */
public final class ControlEventQueue {
    public static final int ACTION_MOVE = 2;
    public static final int DEFAULT_CAPACITY = 256;

    private final int capacity;
    private final ArrayDeque<Event> events;
    private int pendingKeyFrames;
    private boolean closed;

    public ControlEventQueue() {
        this(DEFAULT_CAPACITY);
    }

    public ControlEventQueue(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        this.capacity = capacity;
        this.events = new ArrayDeque<>(capacity);
    }

    /**
     * Enqueues an event, waiting for room when the bounded queue is full.
     * Returning false means the queue was closed or the caller was interrupted.
     */
    public boolean enqueue(Event event) {
        return enqueue(event, true);
    }

    /**
     * UI and media readers must never wait for a blocked socket. At capacity,
     * shed the oldest MOVE. If only ordering barriers remain, allow those to
     * exceed the soft limit until the writer catches up, without losing taps.
     */
    public boolean offer(Event event) {
        return enqueue(event, false);
    }

    private boolean enqueue(Event event, boolean waitForSpace) {
        if (event == null) {
            throw new NullPointerException("event");
        }
        synchronized (events) {
            while (!closed && events.size() >= capacity) {
                Event tail = events.peekLast();
                if (tail != null && tail.canMergeMove(event)) {
                    break;
                }
                if (!waitForSpace) {
                    if (event.kind == Event.Kind.KEY_FRAME_REQUEST && pendingKeyFrames > 0) {
                        return true;
                    }
                    if (events.size() == capacity) {
                        discardOldestMove();
                    }
                    if (event.isMove() && events.size() >= capacity) {
                        return false;
                    }
                    break;
                }
                try {
                    events.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            if (closed) {
                return false;
            }

            Event tail = events.peekLast();
            if (tail != null && tail.canMergeMove(event)) {
                events.removeLast();
            }
            events.addLast(event);
            if (event.kind == Event.Kind.KEY_FRAME_REQUEST) {
                pendingKeyFrames++;
            }
            events.notifyAll();
            return true;
        }
    }

    // Above capacity there are only barriers, so this scan is bounded.
    private void discardOldestMove() {
        Iterator<Event> iterator = events.iterator();
        while (iterator.hasNext()) {
            if (iterator.next().isMove()) {
                iterator.remove();
                return;
            }
        }
    }

    /** Takes the next event, or null after the queue is closed and drained. */
    public Event take() throws InterruptedException {
        return take(0);
    }

    /** A positive timeout also returns null when no event arrives before the deadline. */
    public Event take(long timeoutNs) throws InterruptedException {
        synchronized (events) {
            long deadline = System.nanoTime() + timeoutNs;
            while (events.isEmpty() && !closed) {
                if (timeoutNs <= 0) {
                    events.wait();
                } else {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        return null;
                    }
                    TimeUnit.NANOSECONDS.timedWait(events, remaining);
                }
            }
            if (events.isEmpty()) {
                return null;
            }
            Event event = events.removeFirst();
            if (event.kind == Event.Kind.KEY_FRAME_REQUEST) {
                pendingKeyFrames--;
            }
            events.notifyAll();
            return event;
        }
    }

    /** Removes pending events while keeping the queue usable for a reconnect. */
    public void clear() {
        synchronized (events) {
            events.clear();
            pendingKeyFrames = 0;
            events.notifyAll();
        }
    }

    /** Wakes producers and consumers and permanently rejects new events. */
    public void close() {
        synchronized (events) {
            closed = true;
            events.clear();
            pendingKeyFrames = 0;
            events.notifyAll();
        }
    }

    public boolean isClosed() {
        synchronized (events) {
            return closed;
        }
    }

    public int size() {
        synchronized (events) {
            return events.size();
        }
    }

    public static final class Event {
        public enum Kind {
            CONTROL,
            KEY_FRAME_REQUEST
        }

        private final Kind kind;
        private final byte[] payload;
        private final int action;
        private final int pointerId;

        private Event(Kind kind, byte[] payload, int action, int pointerId) {
            this.kind = kind;
            this.payload = payload;
            this.action = action;
            this.pointerId = pointerId;
        }

        public static Event control(byte[] payload, int action, int pointerId) {
            if (payload == null) {
                throw new NullPointerException("payload");
            }
            return new Event(Kind.CONTROL, Arrays.copyOf(payload, payload.length), action, pointerId);
        }

        public static Event keyFrameRequest() {
            return new Event(Kind.KEY_FRAME_REQUEST, new byte[0], -1, -1);
        }

        public Kind getKind() {
            return kind;
        }

        public byte[] getPayload() {
            return Arrays.copyOf(payload, payload.length);
        }

        public int getAction() {
            return action;
        }

        public int getPointerId() {
            return pointerId;
        }

        private boolean isMove() {
            return kind == Kind.CONTROL && (action & 0xff) == ACTION_MOVE;
        }

        private boolean canMergeMove(Event other) {
            return isMove() && other.isMove() && pointerId == other.pointerId;
        }
    }
}
