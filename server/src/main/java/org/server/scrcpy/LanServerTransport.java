package org.server.scrcpy;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;

/** Server side of the optional LAN transport negotiation. */
final class LanServerTransport {

    private static final int CLIENT_HELLO = 1;
    private static final int SERVER_HELLO = 2;
    private static final int CLIENT_READY = 3;
    private static final int SERVER_ACCEPT = 4;
    private static final int CLIENT_COMMIT = 5;
    private static final int CLIENT_FALLBACK = 6;
    private static final int SERVER_FALLBACK = 7;

    private static final int NEGOTIATION_TIMEOUT_MS = 5000;
    private static final int ACCEPT_POLL_MS = 100;
    private static final int CHANNEL_HANDSHAKE_TIMEOUT_MS = 1800;
    private static final int DECISION_TIMEOUT_MS = 2500;

    private LanServerTransport() {
    }

    static Result open(Socket forwarded, boolean enableAudio) throws IOException {
        return open(forwarded, enableAudio, null);
    }

    static Result open(Socket forwarded, boolean enableAudio, ServerSocket listener) throws IOException {
        DataInputStream bootstrapIn = new DataInputStream(forwarded.getInputStream());
        DataOutputStream bootstrapOut = new DataOutputStream(forwarded.getOutputStream());
        byte[] token = new byte[LanSecureChannel.TOKEN_LENGTH];
        LanSecureChannel video = null;
        LanSecureChannel control = null;
        LanSecureChannel audio = null;
        boolean committed = false;
        try {
            // Leave time for a legacy client waiting for its resolution. Once
            // any bootstrap bytes arrive we must finish that message or abort.
            byte[] request = readMessage(forwarded, 12, deadline(CHANNEL_HANDSHAKE_TIMEOUT_MS), true);
            if (request == null) {
                return fallback(forwarded, bootstrapIn, bootstrapOut);
            }
            ByteBuffer hello = ByteBuffer.wrap(request);
            expect(hello.getInt(), LanSecureChannel.MAGIC, "LAN bootstrap magic");
            expect(hello.getInt(), LanSecureChannel.VERSION, "LAN bootstrap version");
            expect(hello.getInt(), CLIENT_HELLO, "LAN bootstrap request");

            try {
                if (listener == null) listener = new ServerSocket();
                listener.bind(new InetSocketAddress(0));
                listener.setSoTimeout(ACCEPT_POLL_MS);
            } catch (IOException | SecurityException unavailable) {
                bootstrapOut.writeInt(LanSecureChannel.MAGIC);
                bootstrapOut.writeInt(LanSecureChannel.VERSION);
                bootstrapOut.writeInt(SERVER_FALLBACK);
                bootstrapOut.flush();
                return fallback(forwarded, bootstrapIn, bootstrapOut);
            }
            new SecureRandom().nextBytes(token);
            bootstrapOut.writeInt(LanSecureChannel.MAGIC);
            bootstrapOut.writeInt(LanSecureChannel.VERSION);
            bootstrapOut.writeInt(SERVER_HELLO);
            bootstrapOut.writeInt(listener.getLocalPort());
            bootstrapOut.writeInt(enableAudio ? 1 : 0);
            bootstrapOut.writeInt(token.length);
            bootstrapOut.write(token);
            bootstrapOut.flush();

            long negotiationDeadline = deadline(NEGOTIATION_TIMEOUT_MS);
            video = acceptChannel(listener, bootstrapIn, token,
                    LanSecureChannel.CHANNEL_VIDEO, negotiationDeadline);
            if (video != null) {
                control = acceptChannel(listener, bootstrapIn, token,
                        LanSecureChannel.CHANNEL_CONTROL, negotiationDeadline);
            }
            if (control != null && enableAudio) {
                audio = acceptChannel(listener, bootstrapIn, token,
                        LanSecureChannel.CHANNEL_AUDIO, negotiationDeadline);
            }
            closeQuietly(listener);
            listener = null;

            // Always consume the client's decision, including when it races
            // the accept deadline. It must never become a control packet size.
            int ready = readCommand(forwarded);
            if (ready == CLIENT_FALLBACK) {
                return fallback(forwarded, bootstrapIn, bootstrapOut);
            }
            expect(ready, CLIENT_READY, "LAN client decision");
            if (control == null || (enableAudio && audio == null)) {
                bootstrapOut.writeInt(SERVER_FALLBACK);
                bootstrapOut.flush();
                return fallback(forwarded, bootstrapIn, bootstrapOut);
            }
            bootstrapOut.writeInt(SERVER_ACCEPT);
            bootstrapOut.flush();
            int commit = readCommand(forwarded);
            if (commit == CLIENT_FALLBACK) {
                return fallback(forwarded, bootstrapIn, bootstrapOut);
            }
            expect(commit, CLIENT_COMMIT, "LAN client commit");
            forwarded.setSoTimeout(0);
            // Keep TCP backpressure visible to the video queue. Linux may
            // double this hint; automatic growth can otherwise hide seconds
            // of already committed video that the encoder cannot replace.
            try {
                video.socket().setSendBufferSize(32 * 1024);
            } catch (IOException | SecurityException ignored) {
                // Optional socket tuning must never change the committed mode.
            }
            committed = true;
            return Result.direct(forwarded, video, control, audio);
        } finally {
            closeQuietly(listener);
            if (!committed) {
                closeQuietly(audio);
                closeQuietly(control);
                closeQuietly(video);
            }
            Arrays.fill(token, (byte) 0);
        }
    }

    private static long deadline(int milliseconds) {
        return System.nanoTime() + milliseconds * 1_000_000L;
    }

    private static int readCommand(Socket socket) throws IOException {
        return ByteBuffer.wrap(readMessage(socket, 4, deadline(DECISION_TIMEOUT_MS), false)).getInt();
    }

    // SO_TIMEOUT is an idle timeout, so recompute it on every partial read.
    static byte[] readMessage(Socket socket, int size, long deadline, boolean allowSilence) throws IOException {
        InputStream input = socket.getInputStream();
        byte[] message = new byte[size];
        int offset = 0;
        while (offset < size) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new SocketTimeoutException("LAN negotiation timed out");
            socket.setSoTimeout((int) ((remaining + 999_999L) / 1_000_000L));
            try {
                int count = input.read(message, offset, size - offset);
                if (count < 0) throw new EOFException("LAN negotiation interrupted");
                offset += count;
            } catch (SocketTimeoutException e) {
                if (allowSilence && offset == 0) return null;
                throw e;
            }
        }
        return message;
    }

    private static LanSecureChannel acceptChannel(ServerSocket listener,
                                                  DataInputStream bootstrapIn, byte[] token,
                                                  int channel, long deadlineNanos) throws IOException {
        while (System.nanoTime() < deadlineNanos) {
            if (bootstrapIn.available() >= 4) return null;
            Socket socket;
            try {
                socket = listener.accept();
            } catch (SocketTimeoutException ignored) {
                continue;
            } catch (IOException | SecurityException unavailable) {
                return null;
            }
            try {
                long deadline = Math.min(deadlineNanos, deadline(CHANNEL_HANDSHAKE_TIMEOUT_MS));
                LanSecureChannel result = LanSecureChannel.accept(socket, token, channel, deadline);
                socket.setSoTimeout(0);
                return result;
            } catch (IOException | RuntimeException failure) {
                closeQuietly(socket);
            }
        }
        return null;
    }

    private static Result fallback(Socket forwarded, DataInputStream in, DataOutputStream out) throws IOException {
        forwarded.setSoTimeout(0);
        return Result.fallback(forwarded, in, out);
    }

    private static void expect(int actual, int expected, String message) throws IOException {
        if (actual != expected) {
            throw new IOException(message);
        }
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
        }
    }

    static final class Result implements Closeable {
        final Socket forwarded;
        final boolean direct;
        final DataInputStream fallbackInput;
        final DataOutputStream fallbackOutput;
        final LanSecureChannel video;
        final LanSecureChannel control;
        final LanSecureChannel audio;

        private Result(Socket forwarded, boolean direct, DataInputStream fallbackInput,
                       DataOutputStream fallbackOutput, LanSecureChannel video,
                       LanSecureChannel control, LanSecureChannel audio) {
            this.forwarded = forwarded;
            this.direct = direct;
            this.fallbackInput = fallbackInput;
            this.fallbackOutput = fallbackOutput;
            this.video = video;
            this.control = control;
            this.audio = audio;
        }

        static Result fallback(Socket forwarded, DataInputStream in, DataOutputStream out) {
            return new Result(forwarded, false, in, out, null, null, null);
        }

        static Result direct(Socket forwarded, LanSecureChannel video,
                            LanSecureChannel control, LanSecureChannel audio) {
            return new Result(forwarded, true, null, null, video, control, audio);
        }

        @Override
        public void close() {
            closeQuietly(audio);
            closeQuietly(control);
            closeQuietly(video);
            try {
                forwarded.close();
            } catch (IOException ignored) {
            }
        }
    }
}
