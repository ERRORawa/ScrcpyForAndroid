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
import android.util.Log;
import android.view.Surface;

import org.server.scrcpy.audio.AudioCaptureException;
import org.server.scrcpy.model.MediaPacket;
import org.server.scrcpy.model.VideoPacket;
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
import java.util.concurrent.atomic.AtomicBoolean;

public class ScreenEncoder implements Device.RotationListener {

    private static final int DEFAULT_FRAME_RATE = 60; // fps
    private static final int DEFAULT_I_FRAME_INTERVAL = 1; // seconds, lower = faster recovery

    private static final int REPEAT_FRAME_DELAY = 6; // repeat after 6 frames

    private static final int MICROSECONDS_IN_ONE_SECOND = 1_000_000;

    private final AtomicBoolean rotationChanged = new AtomicBoolean();

    private final AtomicBoolean requestKeyFrame = new AtomicBoolean(false);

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

    /**
     * 开启音频流转发
     *
     * @param outputStream
     */
    private void startAudioCapture(OutputStream outputStream) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                AudioEncoder audioEncoder = new AudioEncoder(128000);
                try {
                    audioEncoder.streamScreen(outputStream);
                } catch (IOException e) {
                    Ln.e("audio capture IOException", e);
                } catch (AudioCaptureException e) {
                    Ln.e("audio capture AudioCaptureException", e);
                } catch (Exception e) {
                    Ln.e("audio capture Exception", e);
                }
            }
        }).start();
    }

    public void streamScreen(Options options, Device device, OutputStream outputStream) throws IOException {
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
        outputStream.write(array, 0, array.length);
        outputStream.flush();
        Ln.i("Sent device resolution " + buf[0] + "x" + buf[1]
                + " video=" + buf[2] + "x" + buf[3]
                + " mime=" + mimeType + " encoder=" + (encoderName.isEmpty() ? "default" : encoderName));

        if(options.isEnableAudioForward()){
            startAudioCapture(outputStream);  // start audio capture
        }

        device.setRotationListener(this);
        ScreenCapture capture = new ScreenCapture(device);
        try {
            while (streamOrientation(device, capture, outputStream)) {
                // A rotation requires a fresh input surface and updated dimensions.
            }
        } finally {
            capture.release();
        }
    }

    private boolean streamOrientation(Device device, ScreenCapture capture, OutputStream outputStream) throws IOException {
        Rect size = device.getScreenInfo().getVideoSize().toRect();
        Exception last = null;
        for (String name : encoderCandidates()) {
            // A codec may be creatable but reject optional parameters in configure().
            // Retry on a new codec with only the basic format before changing encoders.
            for (int attempt = 0; attempt < 2; attempt++) {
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
                    return encode(codec, outputStream);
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

    @SuppressLint("NewApi")
    private boolean encode(MediaCodec codec, OutputStream outputStream) throws IOException {
        @SuppressWarnings("checkstyle:MagicNumber")
        boolean eof = false;
        boolean gotFrame = false;
        int noFrameCount = 0;
        MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
        while (!consumeRotationChange() && !eof) {
            // Dopo il primo frame non uccidere l'encoder se lo schermo è fermo:
            // REPEAT_FRAME può non arrivare e un timeout corto causa restart + lag.
            int timeoutUs = gotFrame ? 100_000 : 1_000_000;
            int outputBufferId = codec.dequeueOutputBuffer(bufferInfo, timeoutUs);
            if (outputBufferId == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!gotFrame) {
                    noFrameCount++;
                    if (noFrameCount > 6) {
                        throw new IllegalStateException("Encoder produced no frames");
                    }
                }
                continue;
            }
            noFrameCount = 0;
            eof = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            try {
                if (consumeRotationChange()) {
                    // must restart encoding with new size
                    break;
                }
                if (requestKeyFrame.getAndSet(false)) {
                    Bundle b = new Bundle();
                    b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    codec.setParameters(b);
                    Log.i("Scrcpy", "request new key frame");
                }
                if (outputBufferId >= 0) {
                    ByteBuffer outputBuffer;

                    outputBuffer = codec.getOutputBuffer(outputBufferId);

                    if (bufferInfo.size > 0 && outputBuffer != null) {
                        gotFrame = true;
                        lastGoodEncoder = codec.getName();
                        outputBuffer.position(bufferInfo.offset);
                        outputBuffer.limit(bufferInfo.offset + bufferInfo.size);
                        byte[] b = new byte[outputBuffer.remaining()];
                        outputBuffer.get(b);

                        MediaPacket.Type type = MediaPacket.Type.VIDEO;
                        VideoPacket.Flag flag = VideoPacket.Flag.CONFIG;

                        if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) == MediaCodec.BUFFER_FLAG_END_OF_STREAM) {
                            flag = VideoPacket.Flag.END;
                        } else if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) == MediaCodec.BUFFER_FLAG_KEY_FRAME) {
                            flag = VideoPacket.Flag.KEY_FRAME;
                        } else if (bufferInfo.flags == 0) {
                            flag = VideoPacket.Flag.FRAME;
                        }
                        VideoPacket packet = new VideoPacket(type, flag, bufferInfo.presentationTimeUs, b);
                        outputStream.write(packet.toByteArray());
                    }

                }
            } finally {
                if (outputBufferId >= 0) {
                    codec.releaseOutputBuffer(outputBufferId, false);
                }
            }
        }

        return !eof;
    }
}
