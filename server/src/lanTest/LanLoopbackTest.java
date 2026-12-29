package org.client.scrcpy;

import org.client.scrcpy.model.AudioPacket;
import org.client.scrcpy.model.CommandPacket;
import org.client.scrcpy.model.ControlPacket;
import org.client.scrcpy.model.MediaPacket.Type;
import org.client.scrcpy.model.VideoPacket;
import org.server.scrcpy.DroidConnection;
import org.server.scrcpy.TestServer;
import org.server.scrcpy.TestServer.Fault;

import java.io.DataInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

/** Standalone end-to-end tests, run with sh server/src/lanTest/run.sh. */
public final class LanLoopbackTest {
    private static final String HOST = "127.0.0.1";
    private static final byte[] RESOLUTION = ByteBuffer.allocate(16)
            .putInt(1080).putInt(1920).putInt(720).putInt(1280).array();
    private static final ExecutorService IO = Executors.newCachedThreadPool(task -> {
        Thread worker = new Thread(task);
        worker.setDaemon(true);
        return worker;
    });

    private interface Check {
        void run() throws Exception;
    }

    private interface Session {
        void run(LanTransport client, DroidConnection server) throws Exception;
    }

    public static void main(String[] args) throws Exception {
        try {
            run("mixed ADB/USB", () -> session(false, true, Fault.NONE, LanLoopbackTest::stream));
            run("direct video and control", () -> session(true, false, Fault.NONE, LanLoopbackTest::stream));
            run("direct video, control and audio", () -> session(true, true, Fault.NONE, LanLoopbackTest::stream));
            run("legacy client with LAN enabled on server", () -> session(true, true, Fault.LEGACY, LanLoopbackTest::stream));
            run("disconnect before ready", () -> disconnect(12, false));
            run("disconnect before commit", () -> disconnect(16, false));
            run("commit timeout", () -> disconnect(16, true));
            for (Fault fault : new Fault[]{Fault.VIDEO, Fault.CONTROL, Fault.AUDIO, Fault.BIND, Fault.REFUSED, Fault.SILENT}) {
                run("mixed fallback after " + fault, () -> session(true, true, fault, LanLoopbackTest::stream));
            }
            run("no resolution", () -> session(true, false, Fault.NONE, LanLoopbackTest::noResolution));
            run("truncated resolution", () -> session(true, true, Fault.NONE, (client, server) -> {
                server.getVideoOutputStream().write(RESOLUTION, 0, 7);
                server.close();
                expectClosed(() -> client.videoIn().readFully(new byte[16]));
            }));
            run("no video, mixed audio", () -> session(false, true, Fault.NONE, LanLoopbackTest::noFrame));
            run("no video, direct", () -> session(true, false, Fault.NONE, LanLoopbackTest::noFrame));
            run("no video, separate audio", () -> session(true, true, Fault.NONE, LanLoopbackTest::noFrame));
            run("static screen", () -> session(true, true, Fault.NONE, LanLoopbackTest::staticScreen));
            run("blocked video, live control and close", () -> session(true, true, Fault.NONE, LanLoopbackTest::backpressure));
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (thread.getName().equals("scrcpy-first-video")) {
                    thread.join(1000);
                    check(!thread.isAlive(), "first frame guard leaked");
                }
            }
        } finally {
            IO.shutdownNow();
        }
    }

    private static void run(String name, Check check) throws Exception {
        long start = System.nanoTime();
        try {
            IO.submit(() -> { check.run(); return null; }).get(12, SECONDS);
        } catch (Exception e) {
            throw new AssertionError(name, e);
        }
        System.out.println("PASS " + name + " (" + (System.nanoTime() - start) / 1_000_000 + " ms)");
    }

    private static void check(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }

    private static void session(boolean lan, boolean audio, Fault fault, Session test) throws Exception {
        try (ServerSocket forward = new ServerSocket(0, 1, InetAddress.getByName(HOST));
             Socket app = new Socket(HOST, forward.getLocalPort());
             Socket peer = forward.accept(); TestServer listener = new TestServer(fault)) {
            Future<DroidConnection> opening = IO.submit(() -> listener.open(peer, lan, audio));
            try (LanTransport client = LanTransport.open(app, lan && fault != Fault.LEGACY ? HOST : null);
                 DroidConnection server = opening.get(7, SECONDS)) {
                boolean direct = lan && fault == Fault.NONE;
                check(server.isDirect() == direct && client.isDirect() == direct, "mode disagreement");
                check((client.audioIn() != null) == (direct && audio), "wrong audio mode");
                check((server.getAudioOutputStream() != server.getVideoOutputStream()) == (direct && audio),
                        "wrong server audio routing");
                if (fault != Fault.NONE) listener.checkClosed(audio);
                test.run(client, server);
            }
            if (lan) listener.checkClosed(audio);
            check(app.isClosed() && peer.isClosed(), "forward leaked");
        }
    }

    private static void resolution(LanTransport client, DroidConnection server, long timeout) throws IOException {
        server.getVideoOutputStream().write(RESOLUTION);
        byte[] actual = new byte[16];
        client.videoIn().readFully(actual);
        check(Arrays.equals(actual, RESOLUTION), "resolution misaligned");
        if (timeout == 0) client.finishHandshake();
        else client.finishHandshake(timeout);
    }

    private static byte[] packet(DataInputStream in) throws IOException {
        int length = in.readInt();
        check(length >= 10 && length <= 4 * 1024 * 1024, "media packet size");
        byte[] data = new byte[length];
        in.readFully(data);
        return data;
    }

    private static void control(LanTransport client, DroidConnection server) throws Exception {
        byte[] touch = ByteBuffer.allocate(20).putInt(2).putInt(0).putInt(5).putInt(6).putInt(1).array();
        client.controlOut().write(ControlPacket.toArray(Type.CONTROL, touch));
        client.controlOut().write(CommandPacket.toArray(Type.COMMAND, CommandPacket.CmdType.VIDEO_NEW_KEY_FRAME, new byte[0]));
        client.controlOut().flush();
        Future<?> result = IO.submit(() -> {
            org.server.scrcpy.model.ControlPacket event = (org.server.scrcpy.model.ControlPacket) server.NewReceiveEvent();
            check(Arrays.equals(event.data, touch), "control bytes");
            org.server.scrcpy.model.CommandPacket command = (org.server.scrcpy.model.CommandPacket) server.NewReceiveEvent();
            check(command.cmdType == CommandPacket.CmdType.VIDEO_NEW_KEY_FRAME.getFlag(), "key frame request");
            return null;
        });
        result.get(2, SECONDS);
    }

    private static void stream(LanTransport client, DroidConnection server) throws Exception {
        resolution(client, server, 0);
        control(client, server);
        // Straddle a 64 KiB record boundary on both sides, then send a large keyframe and a burst.
        byte[][] video = {new byte[65536 - 14], new byte[65536 - 13], new byte[4 * 1024 * 1024 - 10], new byte[1201]};
        for (int i = 0; i < video.length; i++) Arrays.fill(video[i], (byte) (i + 1));
        int frames = 128;
        int audioFrames = client.isDirect() && client.audioIn() == null ? 0 : frames;
        Future<?> sendVideo = IO.submit(() -> {
            TestServer.Writer writer = new TestServer.Writer(server, false);
            for (int i = 0; i < frames; i++) writer.send(video[Math.min(i, 3)], i, i == 2 ? 1 : 0);
            return null;
        });
        Future<?> sendAudio = IO.submit(() -> {
            TestServer.Writer writer = new TestServer.Writer(server, true);
            for (int i = 0; i < audioFrames; i++) writer.send(new byte[]{(byte) i}, i, 0);
            return null;
        });
        int v = 0, a = 0;
        while (v < frames || a < audioFrames) {
            // In split mode consume video first to catch any audio written to the wrong socket.
            byte[] data = packet(client.audioIn() != null && v == frames ? client.audioIn() : client.videoIn());
            if (Type.getType(data[0]) == Type.VIDEO) {
                VideoPacket frame = new VideoPacket().fromArray(data);
                check(frame.presentationTimeStamp == v && frame.flag == (v == 2 ? VideoPacket.Flag.KEY_FRAME : VideoPacket.Flag.FRAME)
                        && Arrays.equals(frame.data, video[Math.min(v, 3)]), "video order or payload");
                if (v++ == 0) client.onFirstVideoFrame();
            } else {
                AudioPacket frame = new AudioPacket().fromArray(data);
                check(frame.type == Type.AUDIO && frame.presentationTimeStamp == a && frame.data[0] == (byte) a,
                        "audio order or payload");
                check(client.audioIn() == null || v == frames, "audio on video channel");
                a++;
            }
        }
        sendVideo.get(2, SECONDS);
        sendAudio.get(2, SECONDS);
        control(client, server);
    }

    private static void disconnect(int limit, boolean stall) throws Exception {
        try (ServerSocket forward = new ServerSocket(0, 1, InetAddress.getByName(HOST));
             Socket app = new Socket(HOST, forward.getLocalPort()) {
                 @Override public OutputStream getOutputStream() throws IOException {
                     return new FilterOutputStream(super.getOutputStream()) {
                         private int remaining = limit;
                         @Override public void write(int b) throws IOException {
                             if (remaining-- <= 0) {
                                 if (stall) return;
                                 shutdownOutput();
                             }
                             out.write(b);
                         }
                     };
                 }
             };
             Socket peer = forward.accept(); TestServer listener = new TestServer(Fault.DISCONNECT)) {
            Future<DroidConnection> opening = IO.submit(() -> listener.open(peer, true, true));
            try (LanTransport client = LanTransport.open(app, HOST)) {
                check(stall && client.isDirect(), "unexpected successful negotiation");
                expectClosed(client.videoIn()::readInt);
            } catch (IOException expected) {
                // The ADB forward itself is gone.
                if (stall) throw expected;
            }
            try {
                opening.get(3, SECONDS).close();
                throw new AssertionError("server accepted an interrupted negotiation");
            } catch (ExecutionException e) {
                check(e.getCause() instanceof IOException, "unexpected bootstrap error");
                if (stall) check(e.getCause() instanceof SocketTimeoutException, "expected commit timeout");
            }
            listener.checkClosed(true);
            check(app.isClosed() && peer.isClosed(), "interrupted forward leaked");
        }
    }

    private static void expectClosed(Check action) throws Exception {
        try {
            action.run();
            throw new AssertionError("peer remained open");
        } catch (SocketTimeoutException e) {
            throw e;
        } catch (IOException expected) {
            // EOF or a socket closed by the other thread.
        }
    }

    private static void noResolution(LanTransport client, DroidConnection server) throws Exception {
        try {
            client.videoIn().readFully(new byte[16]);
            throw new AssertionError("no resolution timeout");
        } catch (SocketTimeoutException expected) {
            client.close();
        }
        expectClosed(server::NewReceiveEvent);
    }

    private static void noFrame(LanTransport client, DroidConnection server) throws Exception {
        resolution(client, server, 250);
        new TestServer.Writer(server, false).send(new byte[]{1}, 0, 2);
        packet(client.videoIn());
        if (!client.isDirect() || client.audioIn() != null) {
            new TestServer.Writer(server, true).send(new byte[]{2}, 1, 0);
            packet(client.isDirect() ? client.audioIn() : client.videoIn());
        }
        expectClosed(client.videoIn()::readInt);
        if (client.audioIn() != null) expectClosed(client.audioIn()::readInt);
        expectClosed(server::NewReceiveEvent);
    }

    private static void staticScreen(LanTransport client, DroidConnection server) throws Exception {
        resolution(client, server, 250);
        new TestServer.Writer(server, false).send(new byte[]{1}, 0, 1);
        packet(client.videoIn());
        client.onFirstVideoFrame();
        client.onFirstVideoFrame();
        Future<?> read = IO.submit(() -> { expectClosed(client.videoIn()::readInt); return null; });
        try {
            read.get(450, MILLISECONDS);
            throw new AssertionError("static video timed out");
        } catch (TimeoutException expected) {
            control(client, server);
        }
        server.close();
        read.get(2, SECONDS);
        expectClosed(client.audioIn()::readInt);
    }

    private static void backpressure(LanTransport client, DroidConnection server) throws Exception {
        resolution(client, server, 0);
        Future<?> writing = IO.submit(() -> {
            TestServer.Writer writer = new TestServer.Writer(server, false);
            byte[] large = new byte[1024 * 1024];
            expectClosed(() -> {
                for (int i = 0; i < 64; i++) writer.send(large, i, 1);
            });
            return null;
        });
        check(client.videoIn().readInt() == 1024 * 1024 + 10, "large packet header");
        control(client, server);
        check(!writing.isDone(), "expected pending video writes");
        client.close();
        expectClosed(server::NewReceiveEvent);
        server.close();
        writing.get(2, SECONDS);
    }
}
