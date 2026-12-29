package org.server.scrcpy;

import org.server.scrcpy.model.CommandPacket;
import org.server.scrcpy.model.ControlPacket;
import org.server.scrcpy.model.MediaPacket;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

/** Owns the ADB bootstrap socket and the optional split LAN channels. */
public final class DroidConnection implements Closeable {

    private static final int FORWARD_PORT = 7007;
    private static final int FORWARD_TIMEOUT_MS = 30_000;
    private final DataInputStream inputStream;
    private final OutputStream controlOutputStream;
    private final OutputStream videoOutputStream;
    private final OutputStream audioOutputStream;
    private final LanServerTransport.Result transport;

    private DroidConnection(LanServerTransport.Result transport) {
        this.transport = transport;
        if (transport.direct) {
            inputStream = new DataInputStream(transport.control.input());
            controlOutputStream = transport.control.output();
            videoOutputStream = transport.video.output();
            // The encoder may safely receive the video stream when audio is
            // disabled.  With audio enabled this is a separate channel.
            audioOutputStream = transport.audio == null
                    ? videoOutputStream : transport.audio.output();
        } else {
            inputStream = transport.fallbackInput;
            controlOutputStream = transport.fallbackOutput;
            videoOutputStream = transport.fallbackOutput;
            audioOutputStream = transport.fallbackOutput;
        }
    }

    private static Socket listenAndAccept() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket()) {
            serverSocket.setReuseAddress(true);
            // Only ADB may bootstrap a session. Do not leave an orphaned server
            // occupying this port if the app exits before opening its forward.
            serverSocket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), FORWARD_PORT));
            serverSocket.setSoTimeout(FORWARD_TIMEOUT_MS);
            return serverSocket.accept();
        }
    }

    /** Backward-compatible plain ADB/USB connection. */
    public static DroidConnection open(String ip) throws IOException {
        return open(ip, false, true);
    }

    /** Open the forwarded connection and optionally negotiate split LAN media. */
    public static DroidConnection open(String ip, boolean lanMode,
                                       boolean enableAudio) throws IOException {
        Socket socket = listenAndAccept();
        if (ip != null && !ip.isEmpty()
                && !socket.getInetAddress().getHostAddress().equals(ip)
                && !"127.0.0.1".equals(ip)) {
            Ln.w("ADB forward peer did not match the requested address");
        }
        return fromSocket(socket, lanMode, enableAudio, null);
    }

    static DroidConnection fromSocket(Socket socket, boolean lanMode, boolean enableAudio,
                                      ServerSocket listener) throws IOException {
        try {
            socket.setTcpNoDelay(true);
            LanServerTransport.Result transport = lanMode
                    ? LanServerTransport.open(socket, enableAudio, listener)
                    : LanServerTransport.Result.fallback(socket,
                            new DataInputStream(socket.getInputStream()),
                            new DataOutputStream(socket.getOutputStream()));
            return new DroidConnection(transport);
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    @Override
    public void close() {
        transport.close();
    }

    /** The server-to-client control stream, retained for compatibility. */
    public OutputStream getOutputStream() {
        return controlOutputStream;
    }

    public OutputStream getControlOutputStream() {
        return controlOutputStream;
    }

    public OutputStream getVideoOutputStream() {
        return videoOutputStream;
    }

    public OutputStream getAudioOutputStream() {
        return audioOutputStream;
    }

    public boolean isDirect() {
        return transport.direct;
    }

    int videoSendBufferBytes() {
        try {
            return isDirect() ? transport.video.socket().getSendBufferSize() : -1;
        } catch (IOException | SecurityException ignored) {
            return -1;
        }
    }

    /** Read one original control packet from either direct control or ADB. */
    public MediaPacket NewReceiveEvent() throws IOException {
        int size = inputStream.readInt();
        if (size < 2 || size > 4 * 1024 * 1024) {
            throw new EOFException("Event controller socket closed");
        }
        byte[] packet = new byte[size];
        inputStream.readFully(packet, 0, size);

        MediaPacket.Type type = MediaPacket.Type.getType(packet[0]);
        if (type == null) throw new IOException("Invalid event type");
        switch (type) {
            case CONTROL:
                return new ControlPacket().fromArray(packet);
            case COMMAND:
                return new CommandPacket().fromArray(packet);
            default:
                return null;
        }
    }
}
