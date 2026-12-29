package org.server.scrcpy;

import org.junit.Test;
import org.server.scrcpy.model.MediaPacket;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.*;

public class DirectVideoWriterTest {
    private static final int KEY = 1;
    private static final int CONFIG = 2;
    private static final int END = 4;

    private static DirectVideoWriter writer(OutputStream output) throws IOException {
        DirectVideoWriter video = new DirectVideoWriter(new MediaPacketWriter(output, MediaPacket.Type.VIDEO));
        video.beginCodec();
        return video;
    }

    private static void send(DirectVideoWriter video, int flags, long pts, int size) throws IOException {
        byte[] data = new byte[size + 13];
        Arrays.fill(data, 13, data.length, (byte) pts);
        DirectVideoWriter.Frame frame = video.copy(ByteBuffer.wrap(data).asReadOnlyBuffer(), 13, size, pts, flags);
        assertNotNull(frame);
        Arrays.fill(data, (byte) -1); // codec may reuse storage immediately after release
        video.submit(frame);
    }

    private static void expect(DataInputStream in, int flags, long pts, int size) throws IOException {
        assertEquals(size + 10, in.readInt());
        expectBody(in, flags, pts, size);
    }

    private static void expectBody(DataInputStream in, int flags, long pts, int size) throws IOException {
        assertEquals(MediaPacket.Type.VIDEO.getType(), in.readByte());
        assertEquals(flags, in.readByte());
        assertEquals(pts, in.readLong());
        byte[] expected = new byte[size];
        Arrays.fill(expected, (byte) pts);
        byte[] data = new byte[size];
        in.readFully(data);
        assertArrayEquals(expected, data);
    }

    @Test(timeout = 8000)
    public void blockedTcpWriteDropsLargeDeltasAndResumesAtNewestKey() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (ServerSocket listener = new ServerSocket(0, 1, loopback);
             Socket sender = new Socket(loopback, listener.getLocalPort());
             Socket receiver = listener.accept()) {
            sender.setSendBufferSize(64 * 1024);
            receiver.setReceiveBufferSize(64 * 1024);
            receiver.setSoTimeout(3000);
            DataInputStream in = new DataInputStream(receiver.getInputStream());
            CountDownLatch written = new CountDownLatch(1);
            OutputStream output = new FilterOutputStream(sender.getOutputStream()) {
                @Override public void write(byte[] b, int off, int len) throws IOException {
                    out.write(b, off, len);
                    if (len > 1024 * 1024) written.countDown();
                }
            };
            try (DirectVideoWriter video = writer(output)) {
                int large = 4 * 1024 * 1024 - 10;
                send(video, CONFIG, 0, 30);
                send(video, KEY, 1, large);
                expect(in, CONFIG, 0, 30);
                assertEquals(large + 10, in.readInt());
                assertFalse("large TCP write must really block", written.await(100, MILLISECONDS));

                send(video, 0, 2, 410 * 1024);
                send(video, 0, 3, 410 * 1024);
                for (int i = 4; i < 100; i++) {
                    assertNull("never forward a broken reference chain", video.copy(ByteBuffer.allocate(1), 0, 1, i, 0));
                }
                long now = System.nanoTime();
                assertTrue(video.requestSync(false, now));
                assertFalse(video.requestSync(true, now + 10_000_000L));
                assertFalse(video.requestSync(false, now + 299_999_999L));
                assertTrue("retry while idle", video.requestSync(false, now + 300_000_000L));
                send(video, KEY, 100, 200_000);
                send(video, 0, 101, 70_000);
                send(video, KEY, 102, 300_000);
                send(video, 0, 103, 3000);
                send(video, END, 104, 0);
                assertEquals("codec producer ran ahead of a stalled socket", 1, written.getCount());

                expectBody(in, KEY, 1, large);
                expect(in, KEY, 102, 300_000);
                expect(in, 0, 103, 3000);
                expect(in, END, 104, 0);
                video.drain();
                assertFalse(video.requestSync(false, now + 1_000_000_000L));
                sender.shutdownOutput();
                assertEquals(-1, in.read());
            }
        }
    }

    private static final class Gate extends OutputStream {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        @Override public void write(int b) {
            fail("expected a whole packet");
        }

        @Override public void write(byte[] data, int offset, int length) throws IOException {
            entered.countDown();
            try {
                if (!release.await(2, SECONDS)) throw new IOException("writer gate timeout");
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            bytes.write(data, offset, length);
        }

        DataInputStream finish(DirectVideoWriter video) throws IOException {
            release.countDown();
            video.drain();
            return new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
        }
    }

    @Test(timeout = 4000)
    public void queueStatsIncludeBlockedWriteWithoutWaitingForTheSocket() throws Exception {
        Gate gate = new Gate();
        try (DirectVideoWriter video = writer(gate)) {
            send(video, KEY, 1, 10);
            assertTrue(gate.entered.await(1, SECONDS));
            send(video, 0, 2, 100);
            assertFalse(gate.release.await(20, MILLISECONDS));
            String sample = video.stats(System.nanoTime());
            assertTrue(sample.startsWith("transport=LAN_DIRECT txBytes=114 txFrames=1 peakBytes=114 peakFrames=1 "));
            assertFalse(sample.contains("slowWriteMs=0 "));
            assertTrue(sample.contains(" txDrops=0 encFrames=2 encBytes=110 encKeys=1 sentFrames=0 sentKeys=0 replacedKeys=0 syncRequests=0 encFps="));
            DataInputStream input = gate.finish(video);
            expect(input, KEY, 1, 10);
            expect(input, 0, 2, 100);
            String drained = video.stats(System.nanoTime());
            assertTrue(drained.contains("txBytes=0 txFrames=0"));
            assertFalse(drained.contains("slowWriteMs=0 "));
            assertTrue(drained.endsWith(" sentFrames=2 sentKeys=1 replacedKeys=0 syncRequests=0 encFps=0"));
        }
    }

    @Test(timeout = 4000)
    public void ignoresRequestFloodWhileAUsableKeyIsQueuedOrWritingAndBacksOffWithoutOutput() throws Exception {
        Gate gate = new Gate();
        try (DirectVideoWriter video = writer(gate)) {
            long start = System.nanoTime();
            int requests = 0;
            for (int ms = 0; ms < 8000; ms += 100) {
                if (video.requestSync(true, start + ms * 1_000_000L)) requests++;
            }
            assertEquals(6, requests);
            send(video, KEY, 1, 300_000);
            assertTrue(gate.entered.await(1, SECONDS));
            assertFalse(video.requestSync(true, start + 12_000_000_000L));
            send(video, KEY, 2, 500_000);
            assertFalse(video.requestSync(true, start + 15_000_000_000L));
            DataInputStream in = gate.finish(video);
            expect(in, KEY, 1, 300_000);
            expect(in, KEY, 2, 500_000);
            assertTrue(video.requestSync(true, start + 16_000_000_000L));
            assertTrue(video.requestSync(true, start + 16_300_000_000L));
        }
    }

    @Test(timeout = 4000)
    public void oversizedRecoveryKeySurvivesOverflowAndLossOfItsWholeDependentTail() throws Exception {
        Gate gate = new Gate();
        try (DirectVideoWriter video = writer(gate)) {
            send(video, KEY, 1, 64);
            assertTrue(gate.entered.await(1, SECONDS));
            send(video, 0, 2, 400_000);
            send(video, 0, 3, 400_000);
            assertNull(video.copy(ByteBuffer.allocate(1), 0, 1, 4, 0));
            send(video, KEY, 5, 900_000); // above the normal 768 KiB queue budget
            send(video, 0, 6, 500_000);
            send(video, 0, 7, 500_000);
            assertNull(video.copy(ByteBuffer.allocate(1), 0, 1, 8, 0));
            DataInputStream in = gate.finish(video);
            expect(in, KEY, 1, 64);
            expect(in, KEY, 5, 900_000);
            assertEquals(-1, in.read());
        }
    }

    @Test(timeout = 4000)
    public void boundedBurstProtectsFirstKeyAndRotationConfiguration() throws Exception {
        Gate gate = new Gate();
        try (DirectVideoWriter video = writer(gate)) {
            send(video, CONFIG, 1, 9);
            assertTrue(gate.entered.await(1, SECONDS));
            send(video, KEY, 2, 22);
            for (int i = 3; i < 100; i++) {
                DirectVideoWriter.Frame delta = video.copy(ByteBuffer.allocate(1), 0, 1, i, 0);
                if (delta != null) video.submit(delta);
            }
            assertNull(video.copy(ByteBuffer.allocate(1), 0, 1, 100, 0));
            long now = System.nanoTime();
            assertFalse("avoid generating keys behind a queued key", video.requestSync(false, now));
            assertTrue("refresh a stale key after losing its dependent tail", video.requestSync(false, now + 300_000_000L));
            send(video, KEY, 101, 55);
            send(video, 0, 102, 9);
            video.beginCodec();
            send(video, CONFIG, 103, 12);
            send(video, KEY, 104, 123);
            send(video, 0, 105, 12);
            send(video, KEY, 106, 343);
            send(video, END, 107, 0);
            DataInputStream in = gate.finish(video);
            expect(in, CONFIG, 1, 9);
            expect(in, KEY, 2, 22);
            expect(in, CONFIG, 103, 12);
            expect(in, KEY, 104, 123);
            expect(in, KEY, 106, 343);
            expect(in, END, 107, 0);
            assertEquals(-1, in.read());
        }
    }

    @Test(timeout = 4000)
    public void slowKeyDoesNotReplaceItsSmallDeltaBurstWithAnotherSlowKey() throws Exception {
        Gate gate = new Gate();
        try (DirectVideoWriter video = writer(gate)) {
            send(video, KEY, 1, 120 * 1024);
            assertTrue(gate.entered.await(1, SECONDS));
            for (int i = 2; i <= 18; i++) send(video, 0, i, 1024);
            assertFalse(video.requestSync(false, System.nanoTime() + 320_000_000L));
            DataInputStream in = gate.finish(video);
            expect(in, KEY, 1, 120 * 1024);
            for (int i = 2; i <= 18; i++) expect(in, 0, i, 1024);
            assertEquals(-1, in.read());
        }
    }

    @Test(timeout = 4000)
    public void repeatedConfigDuringLargeKeyBurstCanStartANewChain() throws Exception {
        Gate gate = new Gate();
        try (DirectVideoWriter video = writer(gate)) {
            send(video, KEY, 1, 120 * 1024);
            assertTrue(gate.entered.await(1, SECONDS));
            for (int i = 2; i <= 18; i++) send(video, 0, i, 1024);
            send(video, CONFIG, 19, 10);
            assertNull(video.copy(ByteBuffer.allocate(1), 0, 1, 20, 0));
            send(video, KEY, 21, 1200);
            send(video, END, 22, 0);
            DataInputStream in = gate.finish(video);
            expect(in, KEY, 1, 120 * 1024);
            expect(in, CONFIG, 19, 10);
            expect(in, KEY, 21, 1200);
            expect(in, END, 22, 0);
            assertEquals(-1, in.read());
        }
    }

    @Test(timeout = 4000)
    public void smallDeltasBehindAKeyCannotGrowWithoutBound() throws Exception {
        Gate gate = new Gate();
        try (DirectVideoWriter video = writer(gate)) {
            send(video, KEY, 1, 120 * 1024);
            assertTrue(gate.entered.await(1, SECONDS));
            for (int i = 2; i <= 62; i++) send(video, 0, i, 10);
            assertNull(video.copy(ByteBuffer.allocate(1), 0, 1, 63, 0));
            assertTrue(video.requestSync(false, System.nanoTime()));
            send(video, KEY, 64, 4000);
            DataInputStream in = gate.finish(video);
            expect(in, KEY, 1, 120 * 1024);
            expect(in, KEY, 64, 4000);
            assertEquals(-1, in.read());
        }
    }

    @Test(timeout = 4000)
    public void oldQueueDropsOnlyOnNewActivityAndRejectsDeltasUntilKey() throws Exception {
        Gate gate = new Gate();
        try (DirectVideoWriter video = writer(gate)) {
            send(video, KEY, 1, 1);
            assertTrue(gate.entered.await(1, SECONDS));
            send(video, 0, Long.MAX_VALUE, 2);
            assertFalse(gate.release.await(170, MILLISECONDS));
            long now = System.nanoTime();
            assertTrue(video.requestSync(false, now));
            send(video, 0, Long.MIN_VALUE, 3);
            assertFalse(video.requestSync(true, now + 1));
            assertNull(video.copy(ByteBuffer.allocate(1), 0, 1, 4, 0));
            send(video, KEY, 5, 5);
            send(video, 0, 6, 6);
            DataInputStream in = gate.finish(video);
            expect(in, KEY, 1, 1);
            expect(in, KEY, 5, 5);
            expect(in, 0, 6, 6);
            assertEquals(-1, in.read());
        }
    }

    @Test(timeout = 4000)
    public void staticTailAndEmptyEosSurviveSlowWrite() throws Exception {
        Gate gate = new Gate();
        try (DirectVideoWriter video = writer(gate)) {
            send(video, KEY, 1, 7);
            assertTrue(gate.entered.await(1, SECONDS));
            send(video, 0, 2, 33);
            assertFalse(gate.release.await(170, MILLISECONDS));
            assertTrue(video.requestSync(false, System.nanoTime()));
            video.submit(video.copy(null, 0, 0, 3, END));
            DataInputStream in = gate.finish(video);
            expect(in, KEY, 1, 7);
            expect(in, 0, 2, 33);
            expect(in, END, 3, 0);
            assertEquals(-1, in.read());
        }
    }

    @Test(timeout = 4000)
    public void interruptedPacketFailsEvenDuringIdlePollWithoutWritingAnotherHeader() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        try (DirectVideoWriter video = writer(new OutputStream() {
            @Override public void write(int value) throws IOException {
                if (attempts.incrementAndGet() > 1) throw new IOException("disconnected");
            }
        })) {
            send(video, KEY, 1, 100);
            assertThrows(IOException.class, video::drain);
            assertThrows(IOException.class, () -> video.requestSync(false, System.nanoTime()));
            assertThrows(IOException.class, video::beginCodec);
            assertEquals(2, attempts.get());
        }
    }

    @Test(timeout = 4000)
    public void cleanStreamNeedsFirstKeyAndRetainsEveryDecodablePacket() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DirectVideoWriter video = writer(bytes)) {
            send(video, CONFIG, 0, 18);
            assertNull(video.copy(ByteBuffer.allocate(1), 0, 1, 1, 0));
            assertTrue(video.requestSync(false, System.nanoTime()));
            for (int i = 2; i <= 120; i++) {
                send(video, (i - 2) % 30 == 0 ? KEY : 0, i, 1024 + i);
                video.drain();
            }
            send(video, END | KEY, 121, 2);
            video.drain();
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
            expect(in, CONFIG, 0, 18);
            for (int i = 2; i <= 120; i++) {
                expect(in, (i - 2) % 30 == 0 ? KEY : 0, i, 1024 + i);
            }
            expect(in, END, 121, 2);
            assertEquals(-1, in.read());
            assertFalse(video.requestSync(false, System.nanoTime() + 1_000_000_000L));
        }
    }

    @Test(timeout = 4000)
    public void clientRequestsAreDeferredAndCoalescedWithLocalRecovery() throws Exception {
        try (DirectVideoWriter video = writer(new ByteArrayOutputStream())) {
            assertTrue(video.requestSync(true, 0));
            for (long time = 1_000_000L; time < 300_000_000L; time += 1_000_000L) {
                assertFalse(video.requestSync(true, time));
            }
            assertTrue(video.requestSync(false, 300_000_000L));
            assertFalse(video.requestSync(false, 600_000_000L));
            assertNull(video.copy(ByteBuffer.allocate(1), 0, 1, 1, 0));
            assertTrue(video.requestSync(true, 600_000_000L));
            assertFalse(video.requestSync(false, 600_000_001L));
            send(video, KEY, 2, 10);
            video.drain();
            assertFalse(video.requestSync(false, 900_000_000L));
        }
    }
}
