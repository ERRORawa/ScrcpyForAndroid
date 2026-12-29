package org.client.scrcpy.decoder;

import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo.CodecCapabilities;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

/** A codec and its sole output thread. The owner serializes submit and close. */
final class DecoderSession {
    private final MediaCodec codec;
    private final AudioTrack track;
    private final boolean lowLatency;
    private final DirectVideoStats stats;
    private long pendingVideoPtsUs;
    private boolean inputTooSmall;
    private final Thread output;
    private volatile boolean running = true;

    private DecoderSession(MediaCodec codec, AudioTrack track, boolean lowLatency, DirectVideoStats stats) {
        this.codec = codec;
        this.track = track;
        this.lowLatency = lowLatency;
        this.stats = stats;
        output = new Thread(this::drain, track == null ? "scrcpy-video-decoder" : "scrcpy-audio-decoder");
    }

    static DecoderSession start(MediaFormat format, Surface surface, AudioTrack track, boolean lowLatency) {
        return start(format, surface, track, lowLatency, null);
    }

    static DecoderSession start(MediaFormat format, Surface surface, AudioTrack track, boolean lowLatency,
                                DirectVideoStats stats) {
        MediaCodec codec = null;
        try {
            if (lowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                codec = tryLowLatency(format, surface);
            }
            if (codec == null) {
                codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
                codec.configure(format, surface, null, 0);
                codec.start();
            }
            if (track != null) {
                track.play();
            }
            DecoderSession session = new DecoderSession(codec, track, lowLatency, stats);
            session.output.start();
            return session;
        } catch (IOException | RuntimeException e) {
            release(codec, track);
            throw new IllegalStateException("Could not start decoder", e);
        }
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.R)
    private static MediaCodec tryLowLatency(MediaFormat format, Surface surface) {
        MediaCodec codec = null;
        try {
            // Query with the feature enabled so an unsupported default codec isn't forced into it.
            MediaFormat query = new MediaFormat(format);
            query.setFeatureEnabled(CodecCapabilities.FEATURE_LowLatency, true);
            String name = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(query);
            if (name == null) {
                return null;
            }
            codec = MediaCodec.createByCodecName(name);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (!codec.getCodecInfo().getCapabilitiesForType(mime).isFeatureSupported(CodecCapabilities.FEATURE_LowLatency)) {
                release(codec, null);
                return null;
            }
            MediaFormat fast = new MediaFormat(format);
            fast.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            codec.configure(fast, surface, null, 0);
            codec.start();
            return codec;
        } catch (IOException | RuntimeException e) {
            // Some codecs advertise support but reject the key. Retry with a fresh decoder.
            release(codec, null);
            return null;
        }
    }

    boolean isRunning() {
        return running;
    }

    boolean inputTooSmall() {
        return inputTooSmall;
    }

    boolean submit(byte[] data, int offset, int size, long presentationTimeUs, int flags) {
        inputTooSmall = false;
        if (!running || data == null || offset < 0 || size < 0 || offset > data.length - size) {
            return false;
        }
        try {
            int index = codec.dequeueInputBuffer(lowLatency ? 5_000 : 100_000);
            if (index < 0) {
                return false;
            }
            ByteBuffer buffer = codec.getInputBuffer(index);
            if (buffer == null || size > buffer.remaining()) {
                inputTooSmall = buffer != null;
                codec.queueInputBuffer(index, 0, 0, 0, 0);
                return false;
            }
            buffer.put(data, offset, size);
            if (stats != null) stats.onQueue(presentationTimeUs);
            codec.queueInputBuffer(index, 0, size, presentationTimeUs, flags);
            return true;
        } catch (IllegalStateException e) {
            // A stopped/failed codec cannot accept a recovery keyframe either.
            running = false;
            return false;
        }
    }

    private void drain() {
        try {
            if (track == null) {
                drainVideo();
            } else {
                drainAudio();
            }
        } catch (IllegalStateException ignored) {
            // The surface or audio sink may be lost during a rotation or pause.
        } finally {
            running = false;
        }
    }

    private void drainVideo() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        VideoOutput frames = new VideoOutput(lowLatency, (index, render) -> {
            boolean show = running && render;
            codec.releaseOutputBuffer(index, show);
            if (show && stats != null) stats.onSurface(pendingVideoPtsUs);
        });
        try {
            while (running) {
                int index = codec.dequeueOutputBuffer(info, frames.timeoutUs());
                boolean end = index >= 0 && (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                boolean frame = running && index >= 0 && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0;
                // VideoOutput only renders the newest picture, possibly on a subsequent empty poll.
                if (frame && stats != null) pendingVideoPtsUs = info.presentationTimeUs;
                frames.accept(index, frame, end);
                if (end) {
                    return;
                }
            }
        } finally {
            frames.discard();
        }
    }

    private void drainAudio() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            int index = codec.dequeueOutputBuffer(info, 10_000);
            if (index < 0) {
                continue;
            }
            try {
                ByteBuffer pcm = codec.getOutputBuffer(index);
                if (pcm != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    pcm.limit(info.offset + info.size);
                    pcm.position(info.offset);
                    while (running && pcm.hasRemaining() && track.write(pcm, pcm.remaining(), AudioTrack.WRITE_BLOCKING) > 0) {
                        // A short write advances the ByteBuffer, so continue with the remaining PCM.
                    }
                }
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                return;
            }
        }
    }

    void close() {
        running = false;
        if (track != null) {
            try {
                track.pause(); // Unblocks a pending WRITE_BLOCKING.
            } catch (IllegalStateException ignored) {
            }
        }
        boolean interrupted = false;
        while (output.isAlive()) {
            try {
                output.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        release(codec, track);
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void release(MediaCodec codec, AudioTrack track) {
        if (codec != null) {
            try {
                // release() is also valid after a failed configure or start.
                codec.release();
            } catch (IllegalStateException ignored) {
            }
        }
        if (track != null) {
            track.release();
        }
    }
}
