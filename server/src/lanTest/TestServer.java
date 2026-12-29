package org.server.scrcpy;

import org.server.scrcpy.model.MediaPacket;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

// Only the AGP-generated logging flag is needed for standalone compilation of Ln.
final class BuildConfig {
    static final boolean DEBUG = false;
}

/** Faults affect real TCP sockets; all framing and negotiation stay in production code. */
public final class TestServer extends ServerSocket {
    public enum Fault {
        NONE(0), LEGACY(0), BIND(0), REFUSED(0), SILENT(1), VIDEO(1), CONTROL(2), AUDIO(3), DISCONNECT(3);

        final int count;
        Fault(int count) { this.count = count; }
    }

    private final Fault fault;
    private final List<Socket> accepted = new ArrayList<>();
    private Socket silent;

    public TestServer(Fault fault) throws IOException {
        this.fault = fault;
    }

    public DroidConnection open(Socket forward, boolean lan, boolean audio) throws IOException {
        return DroidConnection.fromSocket(forward, lan, audio, this);
    }

    @Override
    public int getLocalPort() {
        int port = super.getLocalPort();
        if (fault == Fault.REFUSED) {
            try {
                close();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }
        return port;
    }

    @Override
    public void bind(SocketAddress endpoint) throws IOException {
        if (fault == Fault.BIND) {
            throw new IOException("LAN listener unavailable");
        }
        super.bind(new InetSocketAddress("127.0.0.1", 0));
    }

    @Override
    public Socket accept() throws IOException {
        Socket socket = super.accept();
        accepted.add(socket);
        if (fault == Fault.SILENT) {
            silent = socket;
            return super.accept(); // Withhold the first socket until the app's channel timeout.
        }
        if (fault != Fault.DISCONNECT && accepted.size() == fault.count) {
            socket.close();
        }
        return socket;
    }

    @Override
    public void close() throws IOException {
        super.close();
        if (silent != null) silent.close();
    }

    public void checkClosed(boolean audio) {
        int count = fault == Fault.NONE ? (audio ? 3 : 2) : fault.count;
        if (!isClosed()) throw new AssertionError("LAN listener leaked");
        if (accepted.size() != count) {
            throw new AssertionError("Unexpected direct channel count: " + accepted.size());
        }
        for (Socket socket : accepted) {
            if (!socket.isClosed()) {
                throw new AssertionError("Direct channel leaked after " + fault);
            }
        }
    }

    public static final class Writer {
        private final MediaPacketWriter writer;

        public Writer(DroidConnection connection, boolean audio) {
            writer = audio ? new MediaPacketWriter(connection.getAudioOutputStream(), MediaPacket.Type.AUDIO)
                    : new MediaPacketWriter(connection.getVideoOutputStream(), MediaPacket.Type.VIDEO);
        }

        public void send(byte[] data, long pts, int flags) throws IOException {
            writer.write(ByteBuffer.wrap(data), 0, data.length, pts, flags);
        }
    }
}
