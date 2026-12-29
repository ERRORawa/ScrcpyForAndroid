package org.server.scrcpy;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;

import org.server.scrcpy.audio.AudioCapture;
import org.server.scrcpy.audio.AudioCaptureException;
import org.server.scrcpy.audio.AudioConfig;
import org.server.scrcpy.audio.AudioDirectCapture;
import org.server.scrcpy.audio.AudioSource;
import org.server.scrcpy.model.MediaPacket;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;

public class AudioEncoder {
    public static final String MIMETYPE_AUDIO_AAC = "audio/mp4a-latm";
    private static final int MAX_RETRIES = 4;
    private final int bitRate;
    private final AudioCapture capture = new AudioDirectCapture(AudioSource.OUTPUT);

    public AudioEncoder(int bitRate) {
        this.bitRate = bitRate;
    }

    public void streamScreen(OutputStream outputStream) throws IOException, AudioCaptureException {
        MediaPacketWriter audio = new MediaPacketWriter(outputStream, MediaPacket.Type.AUDIO);
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                return; // AudioRecordReader needs AudioRecord.getTimestamp().
            }
            MediaFormat format = MediaFormat.createAudioFormat(MIMETYPE_AUDIO_AAC, AudioConfig.SAMPLE_RATE, AudioConfig.CHANNELS);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
            capture.start();
            // Keep reads, writes and codec teardown on the same thread, including retries.
            for (int attempt = 0; !Thread.currentThread().isInterrupted(); attempt++) {
                MediaCodec codec = MediaCodec.createEncoderByType(MIMETYPE_AUDIO_AAC);
                try {
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    codec.start();
                    encode(codec, audio);
                    return;
                } catch (IllegalStateException | IllegalArgumentException e) {
                    if (attempt >= MAX_RETRIES) {
                        throw e;
                    }
                } finally {
                    codec.release();
                }
            }
        } finally {
            capture.stop();
            // Capture can end without a codec EOS. Signal the reader without
            // closing a socket that may still be carrying video.
            if (!Thread.currentThread().isInterrupted()) {
                audio.finish();
            }
        }
    }

    private void encode(MediaCodec codec, MediaPacketWriter audio) throws IOException {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (!Thread.currentThread().isInterrupted()) {
            int input = codec.dequeueInputBuffer(10_000);
            if (input >= 0) {
                ByteBuffer buffer = codec.getInputBuffer(input);
                if (buffer == null || capture.read(buffer, info) <= 0 || Thread.currentThread().isInterrupted()) {
                    return;
                }
                codec.queueInputBuffer(input, info.offset, info.size, info.presentationTimeUs, info.flags);
            }

            // Give the encoder a chance to return this block before the next blocking read.
            long timeoutUs = 2_000;
            while (!Thread.currentThread().isInterrupted()) {
                int output = codec.dequeueOutputBuffer(info, timeoutUs);
                if (output == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    break;
                }
                if (output < 0) {
                    continue;
                }
                try {
                    ByteBuffer buffer = codec.getOutputBuffer(output);
                    if (buffer != null) {
                        audio.write(buffer, info.offset, info.size, info.presentationTimeUs, info.flags);
                    }
                } finally {
                    codec.releaseOutputBuffer(output, false);
                }
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    return;
                }
                timeoutUs = 0;
            }
        }
    }
}
