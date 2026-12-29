package org.server.scrcpy;

import android.media.MediaCodec;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/** Single producer (codec thread), single writer for the negotiated LAN video socket. */
final class DirectVideoWriter implements AutoCloseable {
    private static final long REQUEST_AFTER_NS = 65_000_000L;
    private static final long REQUEST_INTERVAL_NS = 300_000_000L;
    private static final long MAX_QUEUE_AGE_NS = 140_000_000L;
    private static final int MAX_PENDING_FRAMES = 9;
    private static final int MAX_PENDING_BYTES = 768 * 1024;
    // A large sync frame can occupy the link for several normal frame periods.
    // Never spend another sync frame on a cheaper burst that can still drain.
    private static final int MAX_KEY_TAIL_FRAMES = 60;
    private static final long MAX_KEY_TAIL_NS = 1_000_000_000L;
    private static final int MAX_PAYLOAD = 4 * 1024 * 1024 - 10; // client's packet limit minus media header
    private static final long WRITE_TIMEOUT_NS = 8_000_000_000L;
    private static final long SLOW_WRITE_NS = 5_000_000L;

    static final class Frame {
        final MediaPacketWriter.Packet packet = new MediaPacketWriter.Packet();
        long queuedNs;
        boolean protectedFrame;

        boolean key() {
            return (packet.flags() & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        }
    }

    private final MediaPacketWriter writer;
    private final ArrayDeque<Frame> pending = new ArrayDeque<>();
    private final ArrayDeque<Frame> free = new ArrayDeque<>();
    private int queuedBytes;
    private int queuedKeys;
    private int keyBurstBytes;
    private long keyStartNs;
    private boolean firstKey = true;
    private boolean missingReference;
    private boolean clientRequest;
    private long lastRequestNs = Long.MIN_VALUE;
    private int unanswered;
    private long syncRequests;
    private long lastKeyWrittenNs = Long.MIN_VALUE;
    private boolean writingKey;
    private boolean writing;
    private long writeStartNs;
    private long encoded;
    private long previousEncoded;
    private long previousReportNs = System.nanoTime();
    private long encodedBytes;
    private long encodedKeys;
    private long sent;
    private long sentKeys;
    private long replacedKeys;
    private long slowWriteNs;
    private long peakWriteNs;
    private int peakBytes;
    private int peakFrames;
    private long dropped;
    private boolean closed;
    private IOException failure;

    DirectVideoWriter(MediaPacketWriter writer) {
        this.writer = writer;
        Thread output = new Thread(this::send, "scrcpy-video-writer");
        output.setDaemon(true);
        output.start();
    }

    synchronized void beginCodec() throws IOException {
        checkOutput();
        // A rotation starts a new reference chain. Keep earlier configuration
        // changes in order: the receiver uses them to track display rotation.
        discardTail(true);
        firstKey = true;
        missingReference = false;
        unanswered = 0;
        lastKeyWrittenNs = Long.MIN_VALUE;
    }

    /** Copy exactly once, into the final wire packet. Never wait here for network I/O. */
    Frame copy(ByteBuffer data, int offset, int size, long ptsUs, int flags) throws IOException {
        Frame frame;
        synchronized (this) {
            checkOutput();
            if (size > 0 && (flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0
                    && (flags == 0 || (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0)) {
                encoded++;
                encodedBytes += size;
                if ((flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) encodedKeys++;
            }
            if (flags == 0 && (firstKey || missingReference)) {
                if (!missingReference) unanswered = 0; // new codec with no initial reference
                missingReference = true;
                dropped++;
                return null;
            }
            if (size > MAX_PAYLOAD) throw new IOException("LAN video frame exceeds receiver limit");
            frame = free.pollFirst();
        }
        if (frame == null) frame = new Frame();
        writer.prepare(frame.packet, data, offset, size, ptsUs, flags);
        return frame;
    }

    /** Publish only after releaseOutputBuffer(). The writer never sees codec-owned memory. */
    synchronized void submit(Frame frame) throws IOException {
        checkOutput();
        long now = System.nanoTime();
        int flags = frame.packet.flags();
        boolean config = (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
        boolean end = (flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
        if (config) {
            // A codec may emit another CONFIG without a rotation. End the
            // previous burst before returning to the normal queue limit.
            if (keyBurstBytes != 0) discardTail(false);
            firstKey = true;
        }
        if (frame.key() && !end) {
            // Preserve a small, healthy burst. During a stall jump straight to
            // this independent frame, keeping protected boundaries in order.
            if (missingReference || queuedKeys != 0 || pending.size() >= 3
                    || (writing && now - writeStartNs >= REQUEST_AFTER_NS)
                    || (!pending.isEmpty() && now - pending.getFirst().queuedNs >= REQUEST_AFTER_NS)) {
                discardTail(true);
            }
            frame.protectedFrame = firstKey;
            firstKey = false;
            missingReference = false;
            clientRequest = false;
            unanswered = 0;
        } else {
            frame.protectedFrame = flags != 0;
            if (flags == 0 && !pending.isEmpty() && pending.getLast().packet.flags() == 0
                    && overloaded(now, frame.packet.size())) {
                // Only shed on new activity. An idle screen's final decodable
                // tail can still drain, even if the socket took a long time.
                discardTail(false);
                missingReference = true;
                dropped++;
                recycle(frame);
                return;
            }
        }
        // A pathological stream of protected packets (e.g. repeated codec
        // restarts on a blocked socket) must not grow the queue indefinitely.
        int limit = keyBurstBytes == 0 ? MAX_PENDING_FRAMES : MAX_KEY_TAIL_FRAMES;
        if (pending.size() >= limit + 3 || queuedBytes > 8 * 1024 * 1024) {
            throw new IOException("LAN video output stalled during configuration");
        }
        frame.queuedNs = now;
        pending.addLast(frame);
        queuedBytes += frame.packet.size();
        peakBytes = Math.max(peakBytes, queuedBytes);
        peakFrames = Math.max(peakFrames, pending.size());
        if (frame.key()) queuedKeys++;
        notifyAll();
    }

    private boolean cheaperThanKey(long now, int bytes) {
        return bytes < keyBurstBytes && now - keyStartNs < MAX_KEY_TAIL_NS;
    }

    private boolean overloaded(long now, int size) {
        int total = queuedBytes + size;
        if (total > MAX_PENDING_BYTES) return true;
        if (cheaperThanKey(now, total)) return pending.size() >= MAX_KEY_TAIL_FRAMES;
        return pending.size() >= MAX_PENDING_FRAMES || now - pending.getFirst().queuedNs >= MAX_QUEUE_AGE_NS;
    }

    private void discardTail(boolean includeKeys) {
        keyBurstBytes = 0;
        while (!pending.isEmpty()) {
            Frame last = pending.getLast();
            if (last.protectedFrame || (!includeKeys && last.key())) break;
            pending.removeLast();
            queuedBytes -= last.packet.size();
            if (last.key()) {
                queuedKeys--;
                replacedKeys++;
            } else {
                dropped++;
            }
            recycle(last);
        }
    }

    private void recycle(Frame frame) {
        if (free.size() < 3 && frame.packet.capacity() <= MAX_PENDING_BYTES) {
            free.addFirst(frame);
        }
    }

    /** Coalesce client and local requests. Also called during static-screen polling. */
    synchronized boolean requestSync(boolean fromClient, long nowNs) throws IOException {
        checkOutput();
        // A valid key in flight already services this request. There is no
        // decoder ACK on the wire: allow one round of feedback after the write.
        if (!missingReference && (writingKey || (lastKeyWrittenNs != Long.MIN_VALUE
                && nowNs - lastKeyWrittenNs < REQUEST_INTERVAL_NS))) {
            fromClient = false;
        }
        // An unsent key satisfies a client request. After a later delta was
        // lost, give that key a short chance to drain, then refresh it even on
        // a stalled socket while the codec may still be repeating the screen.
        if (queuedKeys != 0 && (!missingReference || nowNs - pending.getLast().queuedNs < REQUEST_INTERVAL_NS)) {
            return false;
        }
        clientRequest |= fromClient;
        long interval = REQUEST_INTERVAL_NS << Math.max(0, unanswered - 1);
        if (lastRequestNs != Long.MIN_VALUE && nowNs - lastRequestNs < interval) return false;
        // Ask before the hard limit, so an encoder that responds promptly can
        // replace a whole stale chain without first losing a reference.
        boolean delayed = !pending.isEmpty() && pending.getLast().packet.flags() == 0
                && !cheaperThanKey(nowNs, queuedBytes)
                && nowNs - pending.getFirst().queuedNs >= REQUEST_AFTER_NS;
        if (!clientRequest && !missingReference && !delayed) return false;
        clientRequest = false;
        lastRequestNs = nowNs;
        unanswered = Math.min(4, unanswered + 1); // retry at 300, 600, 1200, then 2400 ms
        syncRequests++;
        return true;
    }

    private void checkOutput() throws IOException {
        if (failure != null) throw failure;
        if (closed) throw new IOException("LAN video writer closed");
        if (writing && System.nanoTime() - writeStartNs >= WRITE_TIMEOUT_NS) {
            throw new IOException("LAN video write timed out");
        }
    }

    private void send() {
        try {
            while (true) {
                Frame frame;
                synchronized (this) {
                    while (!closed && pending.isEmpty()) wait();
                    if (closed) return;
                    frame = pending.removeFirst();
                    queuedBytes -= frame.packet.size();
                    if (frame.key()) queuedKeys--;
                    writing = true;
                    writingKey = frame.key();
                    writeStartNs = System.nanoTime();
                    if (frame.key()) {
                        keyBurstBytes = frame.packet.size();
                        keyStartNs = writeStartNs;
                    }
                }
                // Once a packet starts, complete it or fail the connection.
                writer.write(frame.packet);
                long elapsedNs = System.nanoTime() - writeStartNs;
                synchronized (this) {
                    if (frame.key() || frame.packet.flags() == 0) sent++;
                    if (frame.key()) {
                        sentKeys++;
                        lastKeyWrittenNs = System.nanoTime();
                    }
                    if (elapsedNs >= SLOW_WRITE_NS) slowWriteNs += elapsedNs;
                    peakWriteNs = Math.max(peakWriteNs, elapsedNs);
                    writing = false;
                    writingKey = false;
                    if (pending.isEmpty()) keyBurstBytes = 0;
                    recycle(frame);
                    notifyAll();
                }
            }
        } catch (IOException | RuntimeException | InterruptedException e) {
            synchronized (this) {
                failure = new IOException("LAN video write failed", e);
                notifyAll();
            }
        }
    }

    // Includes encryption and socket I/O; long writes are a proxy for backpressure.
    // Log outside the queue lock. Include the unfinished write even on a static screen.
    synchronized String stats(long nowNs) {
        long activeNs = writing ? Math.max(0L, nowNs - writeStartNs) : 0;
        long totalNs = slowWriteNs + (activeNs >= SLOW_WRITE_NS ? activeNs : 0);
        long fps = Math.round((encoded - previousEncoded) * 1e9 / Math.max(1, nowNs - previousReportNs));
        previousReportNs = nowNs;
        previousEncoded = encoded;
        String line = "transport=LAN_DIRECT txBytes=" + queuedBytes + " txFrames=" + pending.size()
                + " peakBytes=" + peakBytes + " peakFrames=" + peakFrames
                + " slowWriteMs=" + totalNs / 1_000_000L
                + " maxWriteMs=" + Math.max(peakWriteNs, activeNs) / 1_000_000L + " txDrops=" + dropped
                + " encFrames=" + encoded + " encBytes=" + encodedBytes + " encKeys=" + encodedKeys
                + " sentFrames=" + sent + " sentKeys=" + sentKeys + " replacedKeys=" + replacedKeys
                + " syncRequests=" + syncRequests + " encFps=" + fps;
        peakWriteNs = 0;
        peakBytes = queuedBytes;
        peakFrames = pending.size();
        return line;
    }

    synchronized void drain() throws IOException {
        while (writing || !pending.isEmpty()) {
            checkOutput();
            try {
                wait(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted draining LAN video", e);
            }
        }
        checkOutput();
    }

    @Override
    public synchronized void close() {
        // Server closes the socket on return, unblocking an in-flight write.
        closed = true;
        pending.clear();
        free.clear();
        notifyAll();
    }
}
