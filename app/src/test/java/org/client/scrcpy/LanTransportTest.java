package org.client.scrcpy;

import org.junit.Test;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class LanTransportTest {

    @Test
    public void nullHostKeepsMixedForwardAndStableStreams() throws Exception {
        ServerSocket listener = new ServerSocket(0);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<byte[]> received = executor.submit(() -> {
            try (Socket socket = listener.accept()) {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                byte[] resolution = new byte[16];
                out.write(resolution);
                out.flush();
                return readBytes(in, 4);
            }
        });
        Socket forwarded = new Socket("127.0.0.1", listener.getLocalPort());
        LanTransport transport = LanTransport.open(forwarded, null);
        assertFalse(transport.isDirect());
        assertNull(transport.audioIn());
        assertNotNull(transport.videoIn());
        assertNotNull(transport.controlOut());
        assertTrue(transport.videoIn() == transport.videoIn());
        byte[] resolution = new byte[16];
        transport.videoIn().readFully(resolution);
        transport.finishHandshake();
        transport.controlOut().write(new byte[]{1, 2, 3, 4});
        transport.controlOut().flush();
        assertArrayEquals(new byte[]{1, 2, 3, 4}, received.get(2, TimeUnit.SECONDS));
        transport.close();
        listener.close();
        executor.shutdownNow();
    }

    @Test
    public void directHandshakeUsesOrderedEncryptedChannels() throws Exception {
        ServerSocket forwardedListener = new ServerSocket(0);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<ServerResult> server = executor.submit(() -> runDirectServer(forwardedListener));
        Socket forwarded = new Socket("127.0.0.1", forwardedListener.getLocalPort());
        LanTransport transport = LanTransport.open(forwarded, "127.0.0.1");
        assertTrue(transport.isDirect());
        assertNotNull(transport.audioIn());

        byte[] resolution = new byte[16];
        transport.videoIn().readFully(resolution);
        transport.finishHandshake();
        assertEquals(16, resolution.length);
        transport.controlOut().write(new byte[]{9, 8, 7});
        transport.controlOut().flush();
        assertArrayEquals(new byte[]{9, 8, 7}, server.get(2, TimeUnit.SECONDS).controlBytes);
        transport.close();
        forwardedListener.close();
        executor.shutdownNow();
    }

    @Test
    public void directFailureReturnsTheForwardedMixedStream() throws Exception {
        ServerSocket forwardedListener = new ServerSocket(0);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<Boolean> server = executor.submit(() -> runFailedServer(forwardedListener));
        Socket forwarded = new Socket("127.0.0.1", forwardedListener.getLocalPort());
        LanTransport transport = LanTransport.open(forwarded, "127.0.0.1");
        assertFalse(transport.isDirect());
        assertNull(transport.audioIn());
        transport.close();
        assertTrue(server.get(2, TimeUnit.SECONDS));
        forwardedListener.close();
        executor.shutdownNow();
    }

    private static ServerResult runDirectServer(ServerSocket forwardedListener) throws Exception {
        byte[] token = new byte[LanTransport.TOKEN_LENGTH];
        ServerSocket directListener = new ServerSocket(0);
        try (Socket forwarded = forwardedListener.accept()) {
            DataInputStream bootstrapIn = new DataInputStream(forwarded.getInputStream());
            DataOutputStream bootstrapOut = new DataOutputStream(forwarded.getOutputStream());
            assertEquals(LanTransport.MAGIC, bootstrapIn.readInt());
            assertEquals(LanTransport.VERSION, bootstrapIn.readInt());
            assertEquals(LanTransport.CLIENT_HELLO, bootstrapIn.readInt());
            bootstrapOut.writeInt(LanTransport.MAGIC);
            bootstrapOut.writeInt(LanTransport.VERSION);
            bootstrapOut.writeInt(LanTransport.SERVER_HELLO);
            bootstrapOut.writeInt(directListener.getLocalPort());
            bootstrapOut.writeInt(1);
            bootstrapOut.writeInt(token.length);
            bootstrapOut.write(token);
            bootstrapOut.flush();

            LanTransport.SecureChannel video = acceptDirect(directListener, token,
                    LanTransport.CHANNEL_VIDEO);
            LanTransport.SecureChannel control = acceptDirect(directListener, token,
                    LanTransport.CHANNEL_CONTROL);
            LanTransport.SecureChannel audio = acceptDirect(directListener, token,
                    LanTransport.CHANNEL_AUDIO);
            assertEquals(LanTransport.CLIENT_READY, bootstrapIn.readInt());
            bootstrapOut.writeInt(LanTransport.SERVER_ACCEPT);
            bootstrapOut.flush();
            assertEquals(LanTransport.CLIENT_COMMIT, bootstrapIn.readInt());

            DataOutputStream videoOut = new DataOutputStream(video.output());
            videoOut.write(new byte[16]);
            videoOut.flush();
            DataInputStream controlIn = new DataInputStream(control.input());
            byte[] controlBytes = readBytes(controlIn, 3);
            audio.close();
            control.close();
            video.close();
            return new ServerResult(controlBytes);
        } finally {
            directListener.close();
        }
    }

    private static boolean runFailedServer(ServerSocket forwardedListener) throws Exception {
        byte[] token = new byte[LanTransport.TOKEN_LENGTH];
        ServerSocket directListener = new ServerSocket(0);
        try (Socket forwarded = forwardedListener.accept()) {
            DataInputStream in = new DataInputStream(forwarded.getInputStream());
            DataOutputStream out = new DataOutputStream(forwarded.getOutputStream());
            assertEquals(LanTransport.MAGIC, in.readInt());
            assertEquals(LanTransport.VERSION, in.readInt());
            assertEquals(LanTransport.CLIENT_HELLO, in.readInt());
            out.writeInt(LanTransport.MAGIC);
            out.writeInt(LanTransport.VERSION);
            out.writeInt(LanTransport.SERVER_HELLO);
            out.writeInt(directListener.getLocalPort());
            out.writeInt(0);
            out.writeInt(token.length);
            out.write(token);
            out.flush();
            directListener.close();
            forwarded.setSoTimeout(2_000);
            return in.readInt() == LanTransport.CLIENT_FALLBACK;
        } finally {
            directListener.close();
        }
    }

    private static LanTransport.SecureChannel acceptDirect(ServerSocket listener,
                                                            byte[] token, int channel)
            throws IOException {
        Socket socket = listener.accept();
        return LanTransport.SecureChannel.server(socket, token, channel);
    }

    private static byte[] readBytes(DataInputStream in, int size) throws IOException {
        byte[] data = new byte[size];
        in.readFully(data);
        return data;
    }

    private static final class ServerResult {
        final byte[] controlBytes;

        ServerResult(byte[] controlBytes) {
            this.controlBytes = controlBytes;
        }
    }
}
