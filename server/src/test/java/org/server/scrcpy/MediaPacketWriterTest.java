package org.server.scrcpy;

import org.junit.Test;
import org.server.scrcpy.model.AudioPacket;
import org.server.scrcpy.model.MediaPacket;
import org.server.scrcpy.model.VideoPacket;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class MediaPacketWriterTest {
    @Test
    public void captureEndSignalsAudioExactlyOnceWithoutClosingMixedVideo() throws Exception {
        ByteArrayOutputStream mixed = new ByteArrayOutputStream();
        MediaPacketWriter audio = new MediaPacketWriter(mixed, MediaPacket.Type.AUDIO);
        MediaPacketWriter video = new MediaPacketWriter(mixed, MediaPacket.Type.VIDEO);
        audio.finish();
        audio.finish();
        video.write(ByteBuffer.wrap(new byte[]{9}), 0, 1, 8, 1);
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        expected.write(AudioPacket.toArray(MediaPacket.Type.AUDIO, AudioPacket.Flag.END, 0, new byte[0]));
        expected.write(VideoPacket.toArray(MediaPacket.Type.VIDEO, VideoPacket.Flag.KEY_FRAME, 8, new byte[]{9}));
        assertArrayEquals(expected.toByteArray(), mixed.toByteArray());
    }

    @Test
    public void captureEndNeverAppendsAfterFailedWrite() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        MediaPacketWriter audio = new MediaPacketWriter(new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                attempts.incrementAndGet();
                throw new IOException("closed");
            }
        }, MediaPacket.Type.AUDIO);
        try {
            audio.write(ByteBuffer.allocate(1), 0, 1, 0, 0);
            fail("expected failed write");
        } catch (IOException expected) {
            audio.finish();
        }
        assertEquals(1, attempts.get());
    }

    @Test
    public void matchesBothLegacySerializersAcrossGrowthOffsetsAndCombinedFlags() throws Exception {
        ByteArrayOutputStream videoBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream audioBytes = new ByteArrayOutputStream();
        MediaPacketWriter video = new MediaPacketWriter(videoBytes, MediaPacket.Type.VIDEO);
        MediaPacketWriter audio = new MediaPacketWriter(audioBytes, MediaPacket.Type.AUDIO);
        int[] codecFlags = {0, 1, 2, 4, 3, 5, 8};
        int[] wireFlags = {0, 1, 2, 4, 1, 4, 2};
        Random random = new Random(42);
        for (int size : new int[]{0, 1, 1010, 1011, 65537, 7}) {
            byte[] payload = new byte[size];
            random.nextBytes(payload);
            ByteBuffer buffer = ByteBuffer.allocateDirect(13 + size + 7);
            buffer.position(13);
            buffer.put(payload);
            for (int i = 0; i < codecFlags.length; i++) {
                long pts = random.nextLong();
                byte flag = (byte) wireFlags[i];
                videoBytes.reset();
                audioBytes.reset();
                video.write(buffer.asReadOnlyBuffer(), 13, size, pts, codecFlags[i]);
                audio.write(buffer.asReadOnlyBuffer(), 13, size, pts, codecFlags[i]);
                assertArrayEquals(VideoPacket.toArray(MediaPacket.Type.VIDEO, VideoPacket.Flag.getFlag(flag), pts, payload),
                        videoBytes.toByteArray());
                assertArrayEquals(AudioPacket.toArray(MediaPacket.Type.AUDIO, AudioPacket.Flag.getFlag(flag), pts, payload),
                        audioBytes.toByteArray());
            }
        }
    }

    @Test
    public void concurrentEncodersWriteWholePacketsOnSharedStream() throws Exception {
        AtomicBoolean writing = new AtomicBoolean();
        AtomicInteger packets = new AtomicInteger();
        OutputStream shared = new OutputStream() {
            @Override
            public void write(int b) {
                fail("Expected a full packet");
            }

            @Override
            public void write(byte[] bytes, int offset, int length) {
                assertTrue("overlapping stream writes", writing.compareAndSet(false, true));
                ByteBuffer packet = ByteBuffer.wrap(bytes, offset, length);
                assertEquals(length - 4, packet.getInt());
                byte type = packet.get();
                assertEquals(0, packet.get());
                assertEquals(type, packet.getLong());
                while (packet.hasRemaining()) {
                    assertEquals(type, packet.get());
                }
                packets.incrementAndGet();
                writing.set(false);
            }
        };
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> video = pool.submit(() -> writeMany(shared, MediaPacket.Type.VIDEO, start));
            Future<?> audio = pool.submit(() -> writeMany(shared, MediaPacket.Type.AUDIO, start));
            start.countDown();
            video.get(5, TimeUnit.SECONDS);
            audio.get(5, TimeUnit.SECONDS);
            assertEquals(1000, packets.get());
        } finally {
            pool.shutdownNow();
        }
    }

    private static Void writeMany(OutputStream output, MediaPacket.Type type, CountDownLatch start) throws Exception {
        MediaPacketWriter writer = new MediaPacketWriter(output, type);
        byte[] payload = new byte[type == MediaPacket.Type.VIDEO ? 4096 : 256];
        Arrays.fill(payload, type.getType());
        ByteBuffer data = ByteBuffer.wrap(payload);
        start.await();
        for (int i = 0; i < 500; i++) {
            writer.write(data, 0, payload.length, type.getType(), 0);
        }
        return null;
    }
}
