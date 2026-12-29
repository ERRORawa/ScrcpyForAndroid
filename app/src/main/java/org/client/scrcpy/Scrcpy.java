package org.client.scrcpy;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.util.Log;
import android.view.MotionEvent;
import android.view.Surface;

import org.client.scrcpy.control.ControlEventQueue;
import org.client.scrcpy.control.DirectFramePacer;
import org.client.scrcpy.decoder.AudioDecoder;
import org.client.scrcpy.decoder.DirectVideoStats;
import org.client.scrcpy.decoder.VideoDecoder;
import org.client.scrcpy.model.AudioPacket;
import org.client.scrcpy.model.ByteUtils;
import org.client.scrcpy.model.CommandPacket;
import org.client.scrcpy.model.ControlPacket;
import org.client.scrcpy.model.MediaPacket;
import org.client.scrcpy.model.VideoPacket;
import org.client.scrcpy.utils.Util;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;

public class Scrcpy extends Service {

    public static final String LOCAL_IP = "127.0.0.1";
    // 本地画面转发占用的端口
    public static final int LOCAL_FORWART_PORT = 7008;
    public static final int DEFAULT_ADB_PORT = 5555;

    private static final String TAG = "Scrcpy";
    private static final int SOCKET_CONNECT_TIMEOUT_MS = 5_000;
    private static final int MAX_PACKET_SIZE = 4 * 1024 * 1024;
    private static final int INITIAL_CONNECTION_ATTEMPTS = 50;
    private static final int RECONNECT_ATTEMPTS = 8;
    private static final long RETRY_DELAY_MS = 100L;
    private static final long ROTATION_SURFACE_WAIT_MS = 2_000L;
    // Immutable marker: discard obsolete automatic retries without cancelling explicit surface requests.
    private static final ControlEventQueue.Event RECOVERY_REQUEST = ControlEventQueue.Event.keyFrameRequest();

    private String serverHost;
    private int serverPort = DEFAULT_ADB_PORT;
    private String lanHost;
    private Surface surface;
    private int screenWidth;
    private int screenHeight;
    private String videoMimeType = "video/avc";

    private volatile ControlEventQueue controlEvents = new ControlEventQueue();
    private volatile VideoDecoder videoDecoder;
    private volatile AudioDecoder audioDecoder;
    private volatile boolean paused;
    private final AtomicBoolean updateAvailable = new AtomicBoolean(false);
    private final IBinder mBinder = new MyServiceBinder();

    private final AtomicBoolean LetServceRunning = new AtomicBoolean(true);
    private final AtomicBoolean disconnectNotified = new AtomicBoolean(false);
    private volatile ServiceCallbacks serviceCallbacks;
    private final int[] remote_dev_resolution = new int[2];
    private final int[] remote_video_resolution = new int[2];
    private volatile boolean socket_status = false;

    private final Object surfaceLock = new Object();
    private long surfaceGeneration;
    private volatile LanTransport activeTransport;
    private volatile Socket forwardedSocket;
    private volatile Thread connectionThread;
    private volatile Thread controlWriterThread;
    private volatile Thread audioReaderThread;

    // Kept for the existing status checks and compatibility with the old API.
    private volatile DataInputStream socketInputStream;
    private volatile DataOutputStream socketOutputStream;

    @Override
    public IBinder onBind(Intent intent) {
        return mBinder;
    }

    public void setServiceCallbacks(ServiceCallbacks callbacks) {
        serviceCallbacks = callbacks;
    }

    public void setParms(Surface newSurface, int newWidth, int newHeight) {
        boolean changed;
        synchronized (surfaceLock) {
            this.screenWidth = newWidth;
            this.screenHeight = newHeight;
            changed = newSurface != null && newSurface != surface;
            if (newSurface != null) {
                this.surface = newSurface;
            }
            updateAvailable.set(true);
            surfaceGeneration++;
            surfaceLock.notifyAll();
        }
        // Surface callbacks also arrive during pause or a slow codec.configure().
        // Leave codec ownership on the reader; a static screen may need a nudge.
        if (changed && socket_status && !paused) {
            requestNewKeyFrameQuietly();
        }
    }

    private boolean isSurfaceReady(Surface displaySurface) {
        if (displaySurface == null) {
            return false;
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            return displaySurface.isValid();
        }
        return true;
    }

    private boolean tryConfigureVideoDecoder(VideoPacket.StreamSettings streamSettings) {
        VideoDecoder decoder = videoDecoder;
        if (streamSettings == null || decoder == null) {
            return false;
        }
        int decodeW = remote_video_resolution[0] > 0
                ? remote_video_resolution[0]
                : (remote_dev_resolution[0] > 0 ? remote_dev_resolution[0] : screenWidth);
        int decodeH = remote_video_resolution[1] > 0
                ? remote_video_resolution[1]
                : (remote_dev_resolution[1] > 0 ? remote_dev_resolution[1] : screenHeight);
        Surface currentSurface = surface;
        if (!isSurfaceReady(currentSurface)) {
            return false;
        }
        decoder.configure(currentSurface, decodeW, decodeH,
                streamSettings.sps, streamSettings.pps, videoMimeType);
        return decoder.isConfigured();
    }

    /** Existing ADB/USB callers remain on the normal transport path. */
    public void start(Surface surface, String serverAdr, int screenHeight, int screenWidth,
                      int delay, boolean enableAudio) {
        start(surface, serverAdr, screenHeight, screenWidth, delay, enableAudio,
                Options.CODEC_H264, null);
    }

    /** Existing callers that select a codec remain source-compatible. */
    public void start(Surface surface, String serverAdr, int screenHeight, int screenWidth,
                      int delay, boolean enableAudio, String videoCodec) {
        start(surface, serverAdr, screenHeight, screenWidth, delay, enableAudio,
                videoCodec, null);
    }

    /**
     * Starts a session using the local forwarded address. A non-null lanHost
     * asks LanTransport to negotiate a direct LAN media path and silently
     * retain the forwarded socket when that negotiation fails.
     */
    public void start(Surface surface, String serverAdr, int screenHeight, int screenWidth,
                      int delay, boolean enableAudio, String videoCodec, String lanHost) {
        Thread oldThread = connectionThread;
        if (oldThread != null && oldThread.isAlive()) {
            return;
        }
        String[] serverInfo = Util.getServerHostAndPort(serverAdr);
        this.serverHost = serverInfo[0];
        this.serverPort = Integer.parseInt(serverInfo[1]);
        this.lanHost = lanHost;
        this.screenHeight = screenHeight;
        this.screenWidth = screenWidth;
        this.surface = surface;
        this.videoMimeType = Options.CODEC_H265.equalsIgnoreCase(videoCodec)
                ? "video/hevc" : "video/avc";
        if (controlEvents.isClosed()) {
            controlEvents = new ControlEventQueue();
        }
        paused = false;
        LetServceRunning.set(true);
        disconnectNotified.set(false);
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                startConnection(serverHost, serverPort, delay, enableAudio, lanHost);
            }
        }, "scrcpy-connection");
        connectionThread = thread;
        thread.start();
    }

    public void pause() {
        paused = true;
        VideoDecoder decoder = videoDecoder;
        if (decoder != null) {
            decoder.stop();
        }
        AudioDecoder audio = audioDecoder;
        if (audio != null) {
            audio.stop();
        }
    }

    public void resume() {
        VideoDecoder decoder = videoDecoder;
        if (decoder != null) {
            decoder.start();
        }
        AudioDecoder audio = audioDecoder;
        if (audio != null) {
            audio.start();
        }
        updateAvailable.set(true);
        paused = false;
        requestNewKeyFrameQuietly();
    }

    public void StopService() {
        LetServceRunning.set(false);
        controlEvents.close();
        closeCurrentTransport();
        Thread thread = connectionThread;
        if (thread != null) {
            thread.interrupt();
        }
        // runConnection's finally owns teardown, including an in-flight configure.
        stopSelf();
    }

    public boolean touchevent(MotionEvent touch_event, boolean landscape, int displayW, int displayH) {
        if (displayW <= 0 || displayH <= 0) {
            return true;
        }

        int[] remote = getOrientedRemoteSize(landscape);
        float remoteW = remote[0];
        float remoteH = remote[1];
        if (remoteW <= 0 || remoteH <= 0) {
            return true;
        }

        int actionMasked = touch_event.getActionMasked();
        int actionIndex = touch_event.getActionIndex();
        int pointerId = touch_event.getPointerId(actionIndex);

        if (actionMasked == MotionEvent.ACTION_MOVE) {
            for (int i = 0; i < touch_event.getPointerCount(); i++) {
                int currentPointerId = touch_event.getPointerId(i);
                int[] mapped = mapTouchToRemote(touch_event.getX(i), touch_event.getY(i),
                        displayW, displayH, remoteW, remoteH);
                sendTouchEvent(touch_event.getAction(), actionMasked, touch_event.getButtonState(),
                        mapped[0], mapped[1], currentPointerId);
            }
        } else {
            int[] mapped = mapTouchToRemote(touch_event.getX(), touch_event.getY(),
                    displayW, displayH, remoteW, remoteH);
            sendTouchEvent(touch_event.getAction(), actionMasked, touch_event.getButtonState(),
                    mapped[0], mapped[1], pointerId);
        }
        return true;
    }

    /**
     * Maps a touch from SurfaceView to remote display pixels, preserving
     * letterboxing when the display aspect ratios differ.
     */
    private static int[] mapTouchToRemote(float touchX, float touchY,
                                          int displayW, int displayH,
                                          float remoteW, float remoteH) {
        float scale = Math.min(displayW / remoteW, displayH / remoteH);
        float contentW = remoteW * scale;
        float contentH = remoteH * scale;
        if (contentW <= 0f || contentH <= 0f) {
            return new int[]{0, 0};
        }
        float offX = (displayW - contentW) / 2f;
        float offY = (displayH - contentH) / 2f;
        int x = Math.round((touchX - offX) * remoteW / contentW);
        int y = Math.round((touchY - offY) * remoteH / contentH);
        if (x < 0) {
            x = 0;
        } else if (x >= (int) remoteW) {
            x = (int) remoteW - 1;
        }
        if (y < 0) {
            y = 0;
        } else if (y >= (int) remoteH) {
            y = (int) remoteH - 1;
        }
        return new int[]{x, y};
    }

    private void sendTouchEvent(int action, int actionMasked, int buttonState,
                                int x, int y, int pointerId) {
        int[] values = new int[]{action, buttonState, x, y, pointerId};
        byte[] array = new byte[values.length * 4];
        for (int i = 0; i < values.length; i++) {
            int value = values[i];
            array[i * 4] = (byte) ((value & 0xFF000000) >> 24);
            array[i * 4 + 1] = (byte) ((value & 0xFF0000) >> 16);
            array[i * 4 + 2] = (byte) ((value & 0xFF00) >> 8);
            array[i * 4 + 3] = (byte) value;
        }
        if (LetServceRunning.get()) {
            controlEvents.offer(ControlEventQueue.Event.control(array, actionMasked, pointerId));
        }
    }

    public int[] get_remote_device_resolution() {
        return remote_dev_resolution;
    }

    public int[] getOrientedRemoteSize(boolean landscape) {
        int w = remote_dev_resolution[0];
        int h = remote_dev_resolution[1];
        if (w > 0 && h > 0) {
            return new int[]{w, h};
        }
        if (landscape) {
            return new int[]{Math.max(w, h), Math.min(w, h)};
        }
        return new int[]{Math.min(w, h), Math.max(w, h)};
    }

    public void applyRemoteRotation() {
        swapPair(remote_dev_resolution);
        swapPair(remote_video_resolution);
    }

    private static void swapPair(int[] values) {
        int tmp = values[0];
        values[0] = values[1];
        values[1] = tmp;
    }

    public boolean check_socket_connection() {
        return socket_status;
    }

    public void sendKeyevent(int keycode) {
        byte[] array = ByteUtils.intToBytes(keycode);
        if (LetServceRunning.get()) {
            controlEvents.offer(ControlEventQueue.Event.control(array, -1, -1));
        }
    }

    private void startConnection(String ip, int port, int delay, boolean enableAudio, String requestedLanHost) {
        int attempts = INITIAL_CONNECTION_ATTEMPTS;
        while (attempts > 0 && LetServceRunning.get()) {
            Socket forwarded = null;
            LanTransport transport = null;
            try {
                forwarded = new Socket();
                forwardedSocket = forwarded;
                if (!LetServceRunning.get()) {
                    return;
                }
                forwarded.setTcpNoDelay(true);
                forwarded.connect(new InetSocketAddress(ip, port), SOCKET_CONNECT_TIMEOUT_MS);

                // LanTransport owns the forwarded socket after open(). It also
                // performs the bounded LAN negotiation and fallback.
                transport = LanTransport.open(forwarded, requestedLanHost);
                activeTransport = transport;
                if (!LetServceRunning.get()) {
                    return;
                }
                DataInputStream videoInput = transport.videoIn();
                DataOutputStream controlOutput = transport.controlOut();
                if (videoInput == null || controlOutput == null) {
                    throw new IOException("transport stream unavailable");
                }

                byte[] handshake = new byte[16];
                videoInput.readFully(handshake);
                transport.finishHandshake();
                updateRemoteResolution(handshake);
                socketInputStream = videoInput;
                socketOutputStream = controlOutput;
                socket_status = true;
                attempts = RECONNECT_ATTEMPTS;

                runConnection(transport, videoInput, controlOutput, transport.audioIn(),
                        delay, enableAudio);
            } catch (Exception e) {
                if (LetServceRunning.get()) {
                    attempts--;
                    Log.w(TAG, "connection ended; retrying");
                }
            } finally {
                closeTransport(transport, forwarded);
                if (activeTransport == transport) {
                    activeTransport = null;
                }
                if (forwardedSocket == forwarded) {
                    forwardedSocket = null;
                }
                socketInputStream = null;
                socketOutputStream = null;
                socket_status = false;
                controlEvents.clear();
            }

            if (!LetServceRunning.get()) {
                return;
            }
            if (attempts <= 0) {
                notifyDisconnectOnce();
                return;
            }
            try {
                Thread.sleep(RETRY_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        if (LetServceRunning.get()) {
            notifyDisconnectOnce();
        }
    }

    private void updateRemoteResolution(byte[] handshake) throws IOException {
        if (handshake.length != 16) {
            throw new IOException("invalid resolution handshake");
        }
        for (int i = 0; i < 4; i++) {
            int value = ((handshake[i * 4] & 0xff) << 24)
                    | ((handshake[i * 4 + 1] & 0xff) << 16)
                    | ((handshake[i * 4 + 2] & 0xff) << 8)
                    | (handshake[i * 4 + 3] & 0xff);
            if (i < 2) {
                remote_dev_resolution[i] = value;
            } else {
                remote_video_resolution[i - 2] = value;
            }
        }
    }

    private void runConnection(LanTransport transport, DataInputStream videoInput,
                               DataOutputStream controlOutput, DataInputStream audioInput,
                               int delay, boolean enableAudio) throws IOException {
        boolean direct = transport.isDirect();
        Log.i(TAG, "transport=" + (direct ? "LAN_DIRECT rcvBufBytes=" + transport.videoReceiveBufferBytes() : "ADB_FORWARD"));
        DirectFramePacer pacer = direct ? new DirectFramePacer() : DirectFramePacer.withoutBacklogLimit();
        LanWifiLock wifiLock = direct ? LanWifiLock.acquire(this) : null;
        Thread writer = null;
        Thread audioReader = null;
        try {
            prepareDecoders(direct, enableAudio);
            DirectVideoStats stats = direct ? videoDecoder.getDirectStats() : null;
            writer = startControlWriter(transport, controlOutput, pacer, stats);
            if (enableAudio && audioInput != null) {
                audioReader = startAudioReader(transport, audioInput, delay);
            }
            readVideoLoop(transport, videoInput, audioInput != null, delay, pacer, stats);
        } finally {
            closeTransport(transport, forwardedSocket);
            if (audioReader != null) {
                audioReader.interrupt();
            }
            if (writer != null) {
                writer.interrupt();
            }
            joinQuietly(audioReader);
            joinQuietly(writer);
            stopDecoders();
            if (wifiLock != null) {
                wifiLock.close();
            }
            if (direct) {
                Log.i(TAG, "video input drops=" + pacer.getDroppedFrames()
                        + " backlogRecoveries=" + pacer.getBacklogRecoveries());
            }
        }
    }

    private void prepareDecoders(boolean direct, boolean enableAudio) {
        stopDecoders();
        VideoDecoder decoder = new VideoDecoder();
        // This must be set before start() so the decoder worker sees the mode
        // from its first input attempt.
        decoder.setLowLatency(direct);
        decoder.start();
        videoDecoder = decoder;

        if (enableAudio) {
            AudioDecoder audio = new AudioDecoder();
            audio.setLowLatency(direct);
            audio.start();
            audioDecoder = audio;
        }
    }

    private void stopDecoders() {
        VideoDecoder decoder = videoDecoder;
        videoDecoder = null;
        if (decoder != null) {
            decoder.stop();
        }
        AudioDecoder audio = audioDecoder;
        audioDecoder = null;
        if (audio != null) {
            audio.stop();
        }
    }

    private Thread startControlWriter(final LanTransport transport,
                                      final DataOutputStream output, final DirectFramePacer pacer,
                                      final DirectVideoStats stats) {
        final ControlEventQueue queue = controlEvents;
        Thread writer = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    long nextReportNs = System.nanoTime() + 1_000_000_000L;
                    long keyRequests = 0;
                    while (LetServceRunning.get() && activeTransport == transport) {
                        long nowNs = System.nanoTime();
                        if (!paused && pacer.retryKeyFrame(nowNs, transport.isDirect() && updateAvailable.get())) {
                            queue.offer(RECOVERY_REQUEST);
                        }
                        // The control writer wakes even when no video is being produced.
                        if (stats != null && nowNs - nextReportNs >= 0) {
                            nextReportNs = nowNs + 1_000_000_000L;
                            Log.i(TAG, "transport=LAN_DIRECT ptsLagMs=" + pacer.getBacklogUs() / 1_000
                                    + " drops=" + pacer.getDroppedFrames() + " backlogRecoveries=" + pacer.getBacklogRecoveries()
                                    + " waitKey=" + pacer.isWaitingForKeyFrame() + " paused=" + paused
                                    + " keyRequests=" + keyRequests
                                    + " rcvBufBytes=" + transport.videoReceiveBufferBytes()
                                    + " rxBytes=" + transport.pendingVideoBytes() + stats.report());
                        }
                        ControlEventQueue.Event event = queue.take(DirectFramePacer.DEFAULT_REQUEST_INTERVAL_NS);
                        if (event == null) {
                            if (queue.isClosed()) {
                                return;
                            }
                            continue;
                        }
                        if (event.getKind() == ControlEventQueue.Event.Kind.KEY_FRAME_REQUEST) {
                            if (transport.isDirect()) {
                                if (event == RECOVERY_REQUEST && (paused || !pacer.needsRecovery(updateAvailable.get()))) continue;
                                pacer.onKeyFrameRequestSent(System.nanoTime());
                                keyRequests++;
                            }
                            output.write(CommandPacket.toArray(MediaPacket.Type.COMMAND,
                                    CommandPacket.CmdType.VIDEO_NEW_KEY_FRAME, new byte[0]));
                        } else {
                            output.write(ControlPacket.toArray(MediaPacket.Type.CONTROL,
                                    event.getPayload()));
                        }
                        output.flush();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (IOException e) {
                    closeTransport(transport, forwardedSocket);
                }
            }
        }, "scrcpy-control-writer");
        controlWriterThread = writer;
        writer.start();
        return writer;
    }

    private Thread startAudioReader(final LanTransport transport,
                                    final DataInputStream input, final int delay) {
        final AudioDecoder decoder = audioDecoder;
        Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    TimestampClock clock = new TimestampClock(transport.isDirect());
                    while (LetServceRunning.get() && activeTransport == transport) {
                        byte[] packet = readPacket(input);
                        if (!processAudioPacket(packet, delay, clock, decoder)) {
                            return;
                        }
                    }
                } catch (IOException | RuntimeException ignored) {
                    // A dedicated audio channel can end while video and control are healthy.
                    decoder.endStream();
                }
            }
        }, "scrcpy-audio-reader");
        audioReaderThread = reader;
        reader.start();
        return reader;
    }

    private void readVideoLoop(LanTransport transport, DataInputStream input,
                               boolean separateAudio, int delay, DirectFramePacer pacer, DirectVideoStats stats) throws IOException {
        VideoPacket.StreamSettings streamSettings = null;
        boolean pendingConfigure = false;
        boolean firstConfigForConnection = true;
        boolean awaitingFirstVideoFrame = true;
        TimestampClock mixedAudioClock = new TimestampClock(transport.isDirect());

        while (LetServceRunning.get() && activeTransport == transport) {
            byte[] packet = readPacket(input);
            if (packet.length < 10) {
                throw new IOException("invalid media header");
            }
            MediaPacket.Type type = MediaPacket.Type.getType(packet[0]);
            if (type == MediaPacket.Type.VIDEO) {
                VideoPacket videoPacket = VideoPacket.readHead(packet);
                if (videoPacket.flag == null) {
                    throw new IOException("invalid video packet");
                }
                boolean frame = videoPacket.flag == VideoPacket.Flag.FRAME
                        || videoPacket.flag == VideoPacket.Flag.KEY_FRAME;
                if (frame && packet.length == videoPacket.headLength()) {
                    continue;
                }
                if (frame && awaitingFirstVideoFrame) {
                    transport.onFirstVideoFrame();
                    awaitingFirstVideoFrame = false;
                }
                if (videoPacket.flag == VideoPacket.Flag.CONFIG) {
                    int dataLength = packet.length - videoPacket.headLength();
                    byte[] data = new byte[dataLength];
                    System.arraycopy(packet, videoPacket.headLength(), data, 0, dataLength);
                    streamSettings = VideoPacket.getStreamSettings(data, "video/hevc".equals(videoMimeType));
                    pendingConfigure = true;
                    pacer.reset();
                    if (!firstConfigForConnection) {
                        long generation = getSurfaceGeneration();
                        applyRemoteRotation();
                        ServiceCallbacks callbacks = serviceCallbacks;
                        if (callbacks != null) {
                            callbacks.loadNewRotation();
                            awaitSurfaceChange(generation);
                        }
                    }
                    firstConfigForConnection = false;
                }
                if (paused || !LetServceRunning.get() || streamSettings == null) {
                    continue;
                }
                // Consume before configure: a concurrent Surface update must survive it.
                pendingConfigure |= updateAvailable.getAndSet(false);
                if (pendingConfigure || !videoDecoder.isConfigured()) {
                    if (!tryConfigureVideoDecoder(streamSettings)) {
                        continue;
                    }
                    pendingConfigure = false;
                    pacer.requireKeyFrame();
                }
                if (frame) {
                    submitVideoFrame(videoPacket, packet, pacer, stats, streamSettings);
                }
            } else if (type == MediaPacket.Type.AUDIO && !separateAudio) {
                processAudioPacket(packet, delay, mixedAudioClock, audioDecoder);
            } else {
                throw new IOException("unexpected media packet");
            }
        }
    }

    private void submitVideoFrame(VideoPacket videoPacket, byte[] packet,
                                  DirectFramePacer pacer, DirectVideoStats stats, VideoPacket.StreamSettings settings) {
        VideoDecoder decoder = videoDecoder;
        if (decoder == null) {
            return;
        }
        int offset = videoPacket.headLength();
        int size = packet.length - offset;
        boolean keyFrame = videoPacket.flag == VideoPacket.Flag.KEY_FRAME;
        long now = System.nanoTime();
        DirectFramePacer.FrameDecision gate = pacer.beforeDecode(
                videoPacket.presentationTimeStamp, keyFrame, now);
        requestIfNeeded(gate);
        long done = now;
        boolean rejected = false;
        if (gate.getAction() == DirectFramePacer.FrameDecision.Action.DECODE) {
            boolean accepted = decoder.tryDecodeSample(packet, offset, size,
                    videoPacket.presentationTimeStamp, videoPacket.flag.getFlag());
            // An oversized sync frame or repeated input starvation can retire
            // the codec. Retry this independent frame once, never replay a P.
            if (!accepted && keyFrame && stats != null && !paused && LetServceRunning.get()
                    && !decoder.isConfigured() && tryConfigureVideoDecoder(settings)) {
                pacer.requireKeyFrame();
                accepted = decoder.tryDecodeSample(packet, offset, size,
                        videoPacket.presentationTimeStamp, videoPacket.flag.getFlag());
            }
            done = System.nanoTime();
            rejected = !accepted;
            DirectFramePacer.FrameDecision result = pacer.afterDecode(
                    videoPacket.presentationTimeStamp, keyFrame, accepted, done);
            requestIfNeeded(result);
        }
        if (stats != null) stats.record(now, done - now, keyFrame, rejected, gate.getBacklogUs());
    }

    private void requestIfNeeded(DirectFramePacer.FrameDecision decision) {
        if (decision.shouldRequestKeyFrame() && LetServceRunning.get()) {
            controlEvents.offer(RECOVERY_REQUEST);
        }
    }

    private boolean processAudioPacket(byte[] packet, int delay, TimestampClock clock,
                                       AudioDecoder decoder) throws IOException {
        if (packet.length < 10) {
            throw new IOException("invalid audio packet");
        }
        AudioPacket audioPacket = AudioPacket.readHead(packet);
        if (audioPacket.type != MediaPacket.Type.AUDIO || audioPacket.flag == null) {
            throw new IOException("invalid audio flag");
        }
        if (audioPacket.flag == AudioPacket.Flag.END) {
            if (decoder != null) {
                decoder.endStream();
            }
            return false;
        } else if (audioPacket.flag == AudioPacket.Flag.CONFIG) {
            clock.reset();
            int dataLength = packet.length - audioPacket.headLength();
            byte[] data = new byte[dataLength];
            System.arraycopy(packet, audioPacket.headLength(), data, 0, dataLength);
            if (decoder != null) {
                decoder.configure(data);
            }
        } else if (paused) {
            clock.reset();
        } else if (decoder != null
                && clock.shouldDecode(audioPacket.presentationTimeStamp, delay)) {
            decoder.decodeSample(packet, audioPacket.headLength(),
                    packet.length - audioPacket.headLength(),
                    audioPacket.presentationTimeStamp, audioPacket.flag.getFlag());
        }
        return true;
    }

    private static byte[] readPacket(DataInputStream input) throws IOException {
        int size;
        try {
            size = input.readInt();
        } catch (EOFException e) {
            throw e;
        }
        if (size <= 0 || size > MAX_PACKET_SIZE) {
            throw new IOException("invalid media packet size");
        }
        byte[] packet = new byte[size];
        input.readFully(packet);
        return packet;
    }

    private long getSurfaceGeneration() {
        synchronized (surfaceLock) {
            return surfaceGeneration;
        }
    }

    private void awaitSurfaceChange(long previousGeneration) {
        long deadline = System.nanoTime() + ROTATION_SURFACE_WAIT_MS * 1_000_000L;
        synchronized (surfaceLock) {
            while (LetServceRunning.get() && surfaceGeneration <= previousGeneration) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return;
                }
                try {
                    long millis = remaining / 1_000_000L;
                    int nanos = (int) (remaining % 1_000_000L);
                    surfaceLock.wait(millis, nanos);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void requestNewKeyFrameQuietly() {
        try {
            requestNewKeyFrame();
        } catch (IOException ignored) {
            // The request is best effort; the media reader owns disconnect handling.
        }
    }

    /** Queues a key-frame command behind all preceding control events. */
    public boolean requestNewKeyFrame() throws IOException {
        if (!LetServceRunning.get() || controlEvents.isClosed()) {
            return false;
        }
        return controlEvents.offer(ControlEventQueue.Event.keyFrameRequest());
    }

    private void closeCurrentTransport() {
        LanTransport transport = activeTransport;
        Socket socket = forwardedSocket;
        closeTransport(transport, socket);
        Thread writer = controlWriterThread;
        if (writer != null) {
            writer.interrupt();
        }
        Thread reader = audioReaderThread;
        if (reader != null) {
            reader.interrupt();
        }
    }

    private void closeTransport(LanTransport transport, Socket socket) {
        if (transport != null) {
            transport.close();
        }
        if (socket != null && transport == null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void joinQuietly(Thread thread) {
        if (thread == null || thread == Thread.currentThread()) {
            return;
        }
        try {
            thread.join(1_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void notifyDisconnectOnce() {
        socket_status = false;
        if (disconnectNotified.compareAndSet(false, true) && serviceCallbacks != null) {
            serviceCallbacks.errorDisconnect();
        }
    }

    private static final class TimestampClock {
        private final boolean monotonic;
        private long basePtsUs = Long.MIN_VALUE;
        private long baseNanos;

        TimestampClock(boolean monotonic) {
            this.monotonic = monotonic;
        }

        void reset() {
            basePtsUs = Long.MIN_VALUE;
            baseNanos = 0L;
        }

        boolean shouldDecode(long ptsUs, int delayMs) {
            long nowNanos = monotonic
                    ? System.nanoTime() : System.currentTimeMillis() * 1_000_000L;
            if (basePtsUs == Long.MIN_VALUE) {
                basePtsUs = ptsUs;
                baseNanos = nowNanos;
                return true;
            }
            long expectedNanos = baseNanos + (ptsUs - basePtsUs) * 1_000L;
            long ageNanos = nowNanos - expectedNanos;
            return ageNanos <= Math.max(0, delayMs) * 1_000_000L;
        }
    }

    public interface ServiceCallbacks {
        void loadNewRotation();

        void errorDisconnect();
    }

    public class MyServiceBinder extends Binder {
        public Scrcpy getService() {
            return Scrcpy.this;
        }
    }
}
