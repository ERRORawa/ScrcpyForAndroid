package org.client.scrcpy.decoder;

import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaFormat;
import android.os.Build;

import java.nio.ByteBuffer;

public class AudioDecoder {
    public static final String MIMETYPE_AUDIO_AAC = "audio/mp4a-latm";
    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = AudioFormat.CHANNEL_OUT_STEREO;
    private static final int ENCODING = AudioFormat.ENCODING_PCM_16BIT;

    private boolean started;
    private boolean lowLatency;
    private byte[] config;
    private DecoderSession session;

    public synchronized void setLowLatency(boolean enabled) {
        lowLatency = enabled;
    }

    public synchronized void start() {
        started = true;
    }

    public synchronized void stop() {
        started = false;
        closeSession();
    }

    /** Unlike a pause, END invalidates the AAC config until the next stream. */
    public synchronized void endStream() {
        config = null;
        closeSession();
    }

    private void closeSession() {
        if (session != null) {
            session.close();
            session = null;
        }
    }

    public synchronized void configure(byte[] data) {
        closeSession();
        // AAC config may only arrive once. Keep it across a pause, even if received while paused.
        config = data.clone();
    }

    private DecoderSession newSession(boolean fastTrack) {
        MediaFormat format = MediaFormat.createAudioFormat(MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 2);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(config));

        AudioTrack.Builder builder = new AudioTrack.Builder()
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                        .setChannelMask(CHANNELS).setEncoding(ENCODING).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNELS, ENCODING));
        if (fastTrack && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
        }
        return DecoderSession.start(format, null, builder.build(), lowLatency);
    }

    public synchronized void decodeSample(byte[] data, int offset, int size, long presentationTimeUs, int flags) {
        if (!started || config == null) {
            return;
        }
        if (session == null) {
            // Open on the media thread, including the first packet after resume.
            if (lowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    session = newSession(true);
                } catch (RuntimeException ignored) {
                    // A low-latency AudioTrack is optional.
                }
            }
            if (session == null) {
                try {
                    session = newSession(false);
                } catch (RuntimeException ignored) {
                    config = null; // Keep video running; retry audio on the next CONFIG.
                    return;
                }
            }
        }
        session.submit(data, offset, size, presentationTimeUs, flags);
    }
}
