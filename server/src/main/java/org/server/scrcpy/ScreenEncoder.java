package org.server.scrcpy;

import android.annotation.SuppressLint;
import android.graphics.Rect;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Surface;

import org.server.scrcpy.model.MediaPacket;
import org.server.scrcpy.wrappers.DisplayManager;
import org.server.scrcpy.wrappers.ServiceManager;
import org.server.scrcpy.wrappers.SurfaceControl;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.atomic.AtomicBoolean;

public class ScreenEncoder implements Device.RotationListener {

    private static final int DEFAULT_FRAME_RATE = 60; // fps
    private static final int DEFAULT_I_FRAME_INTERVAL = 1; // seconds, lower = faster recovery
    private static final int OUTPUT_POLL_US = 100_000;
    private static final long FIRST_FRAME_TIMEOUT_NS = 7_000_000_000L;

    private static final int REPEAT_FRAME_DELAY = 6; // repeat after 6 frames

    private static final int MICROSECONDS_IN_ONE_SECOND = 1_000_000;

    private final AtomicBoolean rotationChanged = new AtomicBoolean();

    private final AtomicBoolean requestKeyFrame = new AtomicBoolean(false);
    private volatile boolean stopped;

    private int bitRate;
    private int frameRate;
    private int iFrameInterval;
    private String mimeType = "video/avc";
    private String encoderName = "";
    private String lastGoodEncoder = "";

    public ScreenEncoder(int bitRate, int frameRate, int iFrameInterval) {
        this(bitRate, frameRate, iFrameInterval, "video/avc", "");
    }

    public ScreenEncoder(int bitRate, int frameRate, int iFrameInterval, String mimeType, String encoderName) {
        this.bitRate = bitRate;
        this.frameRate = frameRate > 0 ? frameRate : DEFAULT_FRAME_RATE;
        this.iFrameInterval = iFrameInterval;
        this.mimeType = mimeType == null || mimeType.isEmpty() ? "video/avc" : mimeType;
        this.encoderName = normalizeEncoderName(encoderName);
    }

    public ScreenEncoder(int bitRate) {
        this(bitRate, DEFAULT_FRAME_RATE, DEFAULT_I_FRAME_INTERVAL);
    }

    public ScreenEncoder(Options options) {
        this(options.getBitRate(), options.getFrameRate(), DEFAULT_I_FRAME_INTERVAL,
                options.getVideoMimeType(),
                options.hasCustomEncoder() ? options.getVideoEncoder() : "");
    }

    private static boolean isUnreliableEncoder(String encoderName) {
        if (encoderName == null) {
            return false;
        }
        String name = encoderName.toLowerCase();
        // c2.v4l2.* su alcuni SoC accetta configure/start ma non emette mai frame.
        return name.contains("v4l2");
    }

    private static boolean isSoftwareEncoder(MediaCodecInfo info, String name) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                return info.isSoftwareOnly();
            } catch (Throwable ignored) {
            }
        }
        String n = name.toLowerCase();
        return n.contains("android") || n.contains("google") || n.contains(".sw.");
    }

    private static boolean supportsMime(MediaCodecInfo info, String mime) {
        String[] types = info.getSupportedTypes();
        if (types == null) {
            return false;
        }
        for (String type : types) {
            if (mime.equalsIgnoreCase(type)) {
                return true;
            }
        }
        return false;
    }

    private List<String> listEncoders(boolean software) {
        List<String> names = new ArrayList<>();
        MediaCodecInfo[] codecs = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
        for (MediaCodecInfo info : codecs) {
            if (info == null || !info.isEncoder() || !supportsMime(info, mimeType)) {
                continue;
            }
            String name = info.getName();
            if (isUnreliableEncoder(name) || isSoftwareEncoder(info, name) != software) {
                continue;
            }
            names.add(name);
        }
        return names;
    }

    private static String normalizeEncoderName(String encoderName) {
        if (encoderName == null) {
            return "";
        }
        String name = encoderName.trim();
        if (name.isEmpty() || Options.DEFAULT_ENCODER.equals(name)) {
            return "";
        }
        return name;
    }

    private Set<String> encoderCandidates() {
        List<String> hw = listEncoders(false);
        List<String> sw = listEncoders(true);
        if (lastGoodEncoder.isEmpty()) {
            Ln.i("HW encoders: " + hw);
            Ln.i("SW encoders: " + sw);
        }
        Set<String> names = new LinkedHashSet<>();
        if (!lastGoodEncoder.isEmpty()) names.add(lastGoodEncoder);
        if (!encoderName.isEmpty()) names.add(encoderName);
        names.addAll(hw);
        names.addAll(sw);
        boolean hevc = "video/hevc".equals(mimeType);
        names.add(hevc ? "c2.android.hevc.encoder" : "c2.android.avc.encoder");
        names.add(hevc ? "OMX.google.hevc.encoder" : "OMX.google.h264.encoder");
        return names;
    }

    private MediaFormat createFormat(Rect size, boolean basic) {
        MediaFormat format = MediaFormat.createVideoFormat(mimeType, size.width(), size.height());
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameInterval);
        if (basic) return format;

        // KEY_LOW_LATENCY is a decoder option. Qualcomm OMX rejects it on encoders.
        format.setInteger("max-bframes", 0);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            format.setInteger(MediaFormat.KEY_LATENCY, 1);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, frameRate);
        }
        format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);
        return format;
    }

    private static IBinder createDisplay() throws Exception {
        // Since Android 12 (preview), secure displays could not be created with shell permissions anymore.
        // On Android 12 preview, SDK_INT is still R (not S), but CODENAME is "S".
        boolean secure = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || (Build.VERSION.SDK_INT == Build.VERSION_CODES.R && !"S".equals(
                Build.VERSION.CODENAME));
        return SurfaceControl.createDisplay("scrcpy", secure);
    }

    private static void setDisplaySurface(IBinder display, Surface surface, Rect deviceRect, Rect displayRect) {
        SurfaceControl.openTransaction();
        try {
            SurfaceControl.setDisplaySurface(display, surface);
            SurfaceControl.setDisplayProjection(display, 0, deviceRect, displayRect);
            SurfaceControl.setDisplayLayerStack(display, 0);
        } finally {
            SurfaceControl.closeTransaction();
        }
    }

    private static void destroyDisplay(IBinder display) {
        SurfaceControl.destroyDisplay(display);
    }

    @Override
    public void onRotationChanged(int rotation) {
        rotationChanged.set(true);
    }

    public boolean consumeRotationChange() {
        return rotationChanged.getAndSet(false);
    }

    public void asyncRequestKeyFrame() {
        requestKeyFrame.set(true);
    }

    /** The controller closes the socket; only the encoding thread touches the codec. */
    public void stop() {
        stopped = true;
    }

    private Thread startAudioCapture(OutputStream outputStream) {
        Thread audio = new Thread(() -> {
            try {
                new AudioEncoder(128000).streamScreen(outputStream);
            } catch (Exception e) {
                Ln.d("Audio capture stopped");
            }
        }, "scrcpy-audio-encoder");
        audio.setDaemon(true);
        audio.start();
        return audio;
    }

    public void streamScreen(Options options, Device device, OutputStream outputStream) throws IOException {
        streamScreen(options, device, outputStream, outputStream);
    }

    public void streamScreen(Options options, Device device, OutputStream videoOutput, OutputStream audioOutput) throws IOException {
        streamScreen(options, device, videoOutput, audioOutput, false, -1);
    }

    void streamScreen(Options options, Device device, OutputStream videoOutput, OutputStream audioOutput,
                      boolean direct, int sndBufBytes) throws IOException {
        // Log.d("ScreenCapture", buildDisplayListMessage());
        Size deviceSize = device.getScreenInfo().getDeviceSize();
        Size videoSize = device.getScreenInfo().getVideoSize();
        int[] buf = new int[]{
                deviceSize.getWidth(), deviceSize.getHeight(),
                videoSize.getWidth(), videoSize.getHeight()
        };
        final byte[] array = new byte[buf.length * 4];
        for (int j = 0; j < buf.length; j++) {
            final int c = buf[j];
            array[j * 4] = (byte) ((c & 0xFF000000) >> 24);
            array[j * 4 + 1] = (byte) ((c & 0xFF0000) >> 16);
            array[j * 4 + 2] = (byte) ((c & 0xFF00) >> 8);
            array[j * 4 + 3] = (byte) (c & 0xFF);
        }
        videoOutput.write(array, 0, array.length);
        videoOutput.flush();
        Ln.i("Sent device resolution " + buf[0] + "x" + buf[1]
                + " video=" + buf[2] + "x" + buf[3]
                + " mime=" + mimeType + " encoder=" + (encoderName.isEmpty() ? "default" : encoderName));

        MediaPacketWriter video = new MediaPacketWriter(videoOutput, MediaPacket.Type.VIDEO);
        device.setRotationListener(this);
        ScreenCapture capture = new ScreenCapture(device);
        Thread audio = options.isEnableAudioForward() ? startAudioCapture(audioOutput) : null;
        Timer stats = direct ? new Timer("scrcpy-video-stats", true) : null;
        try (DirectVideoWriter outgoing = direct ? new DirectVideoWriter(video) : null) {
            if (stats != null) {
                // Keep reporting during a blocked codec or video write. Never wait for ADB stdout on the codec thread.
                stats.schedule(new TimerTask() {
                    @Override public void run() {
                        Ln.i(outgoing.stats(System.nanoTime()) + " sndBufBytes=" + sndBufBytes);
                    }
                }, 750, 1000);
            }
            while (!stopped && streamOrientation(device, capture, video, outgoing)) {
                // A rotation requires a fresh input surface and updated dimensions.
            }
        } finally {
            if (stats != null) stats.cancel();
            // Closing the connection after this method returns also unblocks a pending audio write.
            if (audio != null) {
                audio.interrupt();
            }
            capture.release();
        }
    }

    private boolean streamOrientation(Device device, ScreenCapture capture, MediaPacketWriter video,
                                      DirectVideoWriter outgoing) throws IOException {
        Rect size = device.getScreenInfo().getVideoSize().toRect();
        Exception last = null;
        for (String name : encoderCandidates()) {
            // A codec may be creatable but reject optional parameters in configure().
            // Retry on a new codec with only the basic format before changing encoders.
            for (int attempt = 0; attempt < 2; attempt++) {
                if (stopped) {
                    return false;
                }
                MediaCodec codec;
                try {
                    codec = MediaCodec.createByCodecName(name);
                } catch (IOException | IllegalArgumentException | IllegalStateException e) {
                    Ln.w("Cannot create video encoder " + name + ": " + e);
                    last = e;
                    break;
                }
                Surface surface = null;
                boolean started = false;
                try {
                    MediaFormat format = createFormat(size, attempt != 0);
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    surface = codec.createInputSurface();
                    capture.start(surface);
                    codec.start();
                    started = true;
                    Ln.i("Video encoder started: " + name + (attempt == 0 ? "" : " (basic format)"));
                    return outgoing == null ? encode(codec, video) : encode(codec, video, outgoing);
                } catch (IllegalStateException | IllegalArgumentException e) {
                    Ln.w("Video encoder failed: " + name + " (attempt " + (attempt + 1) + "): " + e);
                    last = e;
                    if (started) break;
                } finally {
                    try {
                        if (started) codec.stop();
                    } catch (Exception ignored) {
                    }
                    try {
                        codec.release();
                    } catch (Exception ignored) {
                    }
                    if (surface != null) {
                        surface.release();
                    }
                }
            }
        }
        throw new IOException("No working video encoder for " + mimeType + " at "
                + size.width() + "x" + size.height(), last);
    }

    public static String buildDisplayListMessage() {
        StringBuilder builder = new StringBuilder("List of displays:");
        DisplayManager displayManager = ServiceManager.getDisplayManager();
        int[] displayIds = displayManager.getDisplayIds();
        if (displayIds == null || displayIds.length == 0) {
            builder.append("\n    (none)");
        } else {
            for (int id : displayIds) {
                builder.append("\n    --display-id=").append(id).append("    (");
                DisplayInfo displayInfo = displayManager.getDisplayInfo(id);
                if (displayInfo != null) {
                    Size size = displayInfo.getSize();
                    builder.append(size.getWidth()).append("x").append(size.getHeight());
                } else {
                    builder.append("size unknown");
                }
                builder.append(")");
            }
        }
        return builder.toString();
    }

    private boolean encode(MediaCodec codec, MediaPacketWriter video) throws IOException {
        return encode(codec, video, null);
    }

    @SuppressLint("NewApi")
    private boolean encode(MediaCodec codec, MediaPacketWriter video, DirectVideoWriter outgoing) throws IOException {
        if (outgoing != null) outgoing.beginCodec();
        @SuppressWarnings("checkstyle:MagicNumber")
        boolean eof = false;
        boolean gotFrame = false;
        long lastOutputNs = System.nanoTime();
        MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
        while (!stopped && !consumeRotationChange() && !eof) {
            // Deltas alone cannot start a direct session, even if the codec
            // keeps producing them and never reports INFO_TRY_AGAIN_LATER.
            if (outgoing != null && !gotFrame && System.nanoTime() - lastOutputNs >= FIRST_FRAME_TIMEOUT_NS) {
                throw new IllegalStateException("Encoder produced no key frame");
            }
            boolean requested = requestKeyFrame.getAndSet(false);
            if (outgoing != null ? outgoing.requestSync(requested, System.nanoTime()) : requested) {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                try {
                    codec.setParameters(b);
                } catch (IllegalArgumentException | IllegalStateException ignored) {
                    // Some encoders only support periodic keyframes. Keep the current stream.
                } catch (UnsupportedOperationException unsupported) {
                    if (outgoing == null) throw unsupported;
                }
            }
            // Check stop and rotation promptly even before the first frame.
            // After startup a static screen may stay idle indefinitely.
            int outputBufferId = codec.dequeueOutputBuffer(bufferInfo, OUTPUT_POLL_US);
            if (outputBufferId == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!gotFrame && System.nanoTime() - lastOutputNs >= FIRST_FRAME_TIMEOUT_NS
                        && !stopped && !rotationChanged.get()) {
                    throw new IllegalStateException("Encoder produced no frames");
                }
                continue;
            }
            if (outputBufferId < 0) {
                continue;
            }
            if (!gotFrame && outgoing == null) {
                lastOutputNs = System.nanoTime();
            }
            eof = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            DirectVideoWriter.Frame frame = null;
            try {
                if (stopped || consumeRotationChange()) {
                    // must restart encoding with new size
                    break;
                }
                ByteBuffer outputBuffer = codec.getOutputBuffer(outputBufferId);
                if (outgoing != null && bufferInfo.size > 0 && outputBuffer == null) {
                    // A missing packet also invalidates any later reference frames.
                    throw new IllegalStateException("Encoder returned no video buffer");
                }
                if (bufferInfo.size > 0 && outputBuffer != null) {
                    if (!gotFrame && (outgoing != null ? (bufferInfo.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            : (bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0)) {
                        gotFrame = true;
                        lastGoodEncoder = codec.getName();
                    }
                    if (outgoing != null) {
                        frame = outgoing.copy(outputBuffer, bufferInfo.offset, bufferInfo.size,
                                bufferInfo.presentationTimeUs, bufferInfo.flags);
                    } else {
                        video.write(outputBuffer, bufferInfo.offset, bufferInfo.size, bufferInfo.presentationTimeUs, bufferInfo.flags);
                    }
                } else if (outgoing != null && eof) {
                    frame = outgoing.copy(null, 0, 0, bufferInfo.presentationTimeUs, bufferInfo.flags);
                }
            } finally {
                codec.releaseOutputBuffer(outputBufferId, false);
            }
            if (frame != null && !stopped) outgoing.submit(frame);
        }

        if (outgoing != null && eof && !stopped) outgoing.drain();
        return !stopped && !eof;
    }
}
