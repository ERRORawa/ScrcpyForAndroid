package org.client.scrcpy.decoder;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.view.Surface;

import java.nio.ByteBuffer;

public class VideoDecoder {
    private static final int MAX_REJECTED_KEY_FRAMES = 3;
    private boolean started;
    private boolean lowLatency;
    private DirectVideoStats stats;
    private DecoderSession session;
    private int rejectedKeyFrames;
    private int inputSizeHint;
    private boolean hintUnsupported;

    public synchronized void setLowLatency(boolean enabled) {
        lowLatency = enabled;
        stats = enabled ? new DirectVideoStats() : null;
    }

    public synchronized DirectVideoStats getDirectStats() {
        return stats;
    }

    public synchronized void start() {
        started = true;
    }

    public synchronized void stop() {
        started = false;
        closeSession();
    }

    public synchronized boolean isConfigured() {
        return session != null && session.isRunning();
    }

    private void closeSession() {
        rejectedKeyFrames = 0;
        if (session != null) {
            session.close();
            session = null;
        }
    }

    public void configure(Surface surface, int width, int height, ByteBuffer csd0, ByteBuffer csd1) {
        configure(surface, width, height, csd0, csd1, "video/avc");
    }

    public synchronized void configure(Surface surface, int width, int height, ByteBuffer csd0, ByteBuffer csd1, String mimeType) {
        if (!started || surface == null || !surface.isValid()) {
            return;
        }
        closeSession();
        String mime = mimeType == null || mimeType.isEmpty() ? "video/avc" : mimeType;
        MediaFormat format = MediaFormat.createVideoFormat(mime, Math.max(width, 16), Math.max(height, 16));
        if (csd0 != null) {
            format.setByteBuffer("csd-0", csd0.duplicate());
        }
        // HEVC packs VPS/SPS/PPS into csd-0. AVC has a separate PPS.
        if (csd1 != null && "video/avc".equals(mime)) {
            format.setByteBuffer("csd-1", csd1.duplicate());
        }
        if (stats != null) stats.onConfigure();
        if (lowLatency && inputSizeHint > 0 && !hintUnsupported) {
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, inputSizeHint);
            try {
                session = DecoderSession.start(format, surface, null, true, stats);
            } catch (IllegalStateException rejectedHint) {
                // Some vendor decoders reject this optional key. Rebuild the original format once.
                hintUnsupported = true;
                configure(surface, width, height, csd0, csd1, mimeType);
            }
            return;
        }
        session = DecoderSession.start(format, surface, null, lowLatency, stats);
    }

    public void decodeSample(byte[] data, int offset, int size, long presentationTimeUs, int flags) {
        tryDecodeSample(data, offset, size, presentationTimeUs, flags);
    }

    public synchronized boolean tryDecodeSample(byte[] data, int offset, int size, long presentationTimeUs, int flags) {
        if (session == null) {
            return false;
        }
        boolean accepted = session.submit(data, offset, size, presentationTimeUs, flags);
        if (!accepted && stats != null && session.inputTooSmall()) {
            stats.onOversize(size);
            if (!hintUnsupported && size > inputSizeHint && size <= 4 * 1024 * 1024) {
                // Round up only after observing a short input buffer. Preserve this
                // high-water mark across codec restarts, bounded by the packet limit.
                inputSizeHint = Math.max(256 * 1024, Integer.highestOneBit(size - 1) << 1);
                closeSession();
            }
            // Recreating the same codec repeatedly cannot fix an ignored size hint.
            return false;
        }
        if (accepted) {
            rejectedKeyFrames = 0;
        } else if ((flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 && ++rejectedKeyFrames >= MAX_REJECTED_KEY_FRAMES) {
            // A codec may keep timing out without throwing. Let the media reader
            // recreate it from the stored config before the next recovery frame.
            closeSession();
        }
        return accepted;
    }
}
