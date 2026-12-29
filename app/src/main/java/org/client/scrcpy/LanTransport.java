package org.client.scrcpy;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Timer;
import java.util.TimerTask;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Negotiates the optional LAN transport over the already authenticated ADB
 * forward.  The forward remains the complete fallback transport until the
 * requested direct channels have authenticated and both peers have committed.
 *
 * <p>The direct sockets use a short-lived PSK delivered through ADB, HMAC for
 * peer authentication, and AES-GCM records for confidentiality and integrity.
 * A new PSK is generated for every server session and is never logged or put
 * in a shell argument.</p>
 */
public final class LanTransport implements Closeable {

    static final int MAGIC = 0x53434c4e; // "SCLN"
    static final int VERSION = 1;
    static final int CLIENT_HELLO = 1;
    static final int SERVER_HELLO = 2;
    static final int CLIENT_READY = 3;
    static final int SERVER_ACCEPT = 4;
    static final int CLIENT_COMMIT = 5;
    static final int CLIENT_FALLBACK = 6;
    static final int SERVER_FALLBACK = 7;

    static final int CHANNEL_VIDEO = 1;
    static final int CHANNEL_CONTROL = 2;
    static final int CHANNEL_AUDIO = 3;

    static final int TOKEN_LENGTH = 32;
    static final int NONCE_LENGTH = 32;
    static final int HANDSHAKE_TIMEOUT_MS = 1800;
    static final int FIRST_VIDEO_TIMEOUT_MS = 5000;
    private static final long FIRST_FRAME_TIMEOUT_MS = 30_000L;
    static final int MAX_RECORD = 64 * 1024;
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_NONCE_LENGTH = 12;
    private static final int RECORD_HEADER = 4 + GCM_NONCE_LENGTH;

    private final Socket forwarded;
    private final boolean direct;
    private final SecureChannel videoChannel;
    private final SecureChannel controlChannel;
    private final SecureChannel audioChannel;
    private final DataInputStream videoInput;
    private final DataInputStream audioInput;
    private final DataOutputStream controlOutput;
    private boolean closed;
    private boolean firstFrameReceived;
    private Timer firstFrameTimer;

    private LanTransport(Socket forwarded, DataInputStream videoInput,
                         DataInputStream audioInput, DataOutputStream controlOutput) {
        this.forwarded = forwarded;
        this.direct = false;
        this.videoChannel = null;
        this.controlChannel = null;
        this.audioChannel = null;
        this.videoInput = videoInput;
        this.audioInput = audioInput;
        this.controlOutput = controlOutput;
    }

    private LanTransport(Socket forwarded, SecureChannel videoChannel,
                         SecureChannel controlChannel, SecureChannel audioChannel) {
        this.forwarded = forwarded;
        this.direct = true;
        this.videoChannel = videoChannel;
        this.controlChannel = controlChannel;
        this.audioChannel = audioChannel;
        this.videoInput = new DataInputStream(videoChannel.input());
        this.audioInput = audioChannel == null ? null : new DataInputStream(audioChannel.input());
        this.controlOutput = new DataOutputStream(controlChannel.output());
    }

    /**
     * Open a transport on an already connected 127.0.0.1:7008 forward.
     * A null host deliberately skips all LAN negotiation and preserves the
     * original mixed ADB stream byte-for-byte.
     */
    public static LanTransport open(Socket forwarded, String lanHost) throws IOException {
        if (forwarded == null) {
            throw new IOException("Missing forwarded socket");
        }
        forwarded.setTcpNoDelay(true);
        if (lanHost == null || lanHost.trim().isEmpty()) {
            return fallback(forwarded, null, null);
        }

        DataInputStream bootstrapIn = new DataInputStream(forwarded.getInputStream());
        DataOutputStream bootstrapOut = new DataOutputStream(forwarded.getOutputStream());
        byte[] token = new byte[TOKEN_LENGTH];
        SecureChannel video = null;
        SecureChannel control = null;
        SecureChannel audio = null;
        boolean committed = false;
        try {
            bootstrapOut.write(ByteBuffer.allocate(12).putInt(MAGIC).putInt(VERSION).putInt(CLIENT_HELLO).array());
            bootstrapOut.flush();

            long helloDeadline = System.nanoTime() + FIRST_VIDEO_TIMEOUT_MS * 1_000_000L;
            ByteBuffer hello = readMessage(forwarded, new byte[12], helloDeadline);
            expect(hello.getInt(), MAGIC, "LAN bootstrap magic");
            expect(hello.getInt(), VERSION, "LAN bootstrap version");
            int status = hello.getInt();
            if (status == SERVER_FALLBACK) {
                return fallback(forwarded, bootstrapIn, bootstrapOut);
            }
            expect(status, SERVER_HELLO, "LAN bootstrap response");
            ByteBuffer settings = readMessage(forwarded, new byte[12], helloDeadline);
            int port = settings.getInt();
            boolean audioEnabled = settings.getInt() != 0;
            int tokenLength = settings.getInt();
            if (port <= 0 || port > 65535 || tokenLength != TOKEN_LENGTH) {
                throw new IOException("Invalid LAN bootstrap");
            }
            readMessage(forwarded, token, helloDeadline);

            long negotiationDeadline = System.nanoTime()
                    + FIRST_VIDEO_TIMEOUT_MS * 1_000_000L;
            try {
                video = connectChannel(lanHost, port, token, CHANNEL_VIDEO, negotiationDeadline);
                control = connectChannel(lanHost, port, token, CHANNEL_CONTROL, negotiationDeadline);
                if (audioEnabled) {
                    audio = connectChannel(lanHost, port, token, CHANNEL_AUDIO, negotiationDeadline);
                }
                video.socket().setSoTimeout(FIRST_VIDEO_TIMEOUT_MS);
            } catch (IOException | SecurityException unavailable) {
                bootstrapOut.writeInt(CLIENT_FALLBACK);
                bootstrapOut.flush();
                return fallback(forwarded, bootstrapIn, bootstrapOut);
            }

            // From READY onwards only an explicit server decision can safely
            // switch streams. A truncated ADB reply is not a resolution header.
            bootstrapOut.writeInt(CLIENT_READY);
            bootstrapOut.flush();
            int response = readMessage(forwarded, new byte[4],
                    System.nanoTime() + HANDSHAKE_TIMEOUT_MS * 1_000_000L).getInt();
            if (response == SERVER_FALLBACK) {
                return fallback(forwarded, bootstrapIn, bootstrapOut);
            }
            expect(response, SERVER_ACCEPT, "LAN transport was not accepted");
            forwarded.setSoTimeout(0);
            bootstrapOut.writeInt(CLIENT_COMMIT);
            bootstrapOut.flush();
            committed = true;
            // A hint, not a hard limit. Avoid growing an already small receive
            // window on systems that double SO_RCVBUF. Only tune committed video.
            try {
                if (video.socket().getReceiveBufferSize() > 64 * 1024) {
                    video.socket().setReceiveBufferSize(32 * 1024);
                }
            } catch (IOException | SecurityException ignored) {
                // A platform socket policy must not change the negotiated mode.
            }
            return new LanTransport(forwarded, video, control, audio);
        } catch (IOException | RuntimeException e) {
            closeQuietly(forwarded);
            throw e;
        } finally {
            if (!committed) {
                closeQuietly(audio);
                closeQuietly(control);
                closeQuietly(video);
            }
            Arrays.fill(token, (byte) 0);
        }
    }

    private static void expect(int actual, int expected, String message) throws IOException {
        if (actual != expected) {
            throw new IOException(message);
        }
    }

    private static SecureChannel connectChannel(String host, int port, byte[] token,
                                                int channel, long deadlineNanos) throws IOException {
        Socket socket = new Socket();
        try {
            long deadline = Math.min(deadlineNanos, System.nanoTime() + HANDSHAKE_TIMEOUT_MS * 1_000_000L);
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(host, port), remainingMs(deadline));
            SecureChannel result = SecureChannel.client(socket, token, channel, deadline);
            socket.setSoTimeout(0);
            return result;
        } catch (IOException e) {
            closeQuietly(socket);
            throw e;
        } catch (RuntimeException e) {
            closeQuietly(socket);
            throw new IOException("LAN channel failed", e);
        }
    }

    private static int remainingMs(long deadline) throws SocketTimeoutException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new SocketTimeoutException("LAN negotiation timed out");
        return (int) ((remaining + 999_999L) / 1_000_000L);
    }

    private static ByteBuffer readMessage(Socket socket, byte[] bytes, long deadline) throws IOException {
        InputStream input = socket.getInputStream();
        int offset = 0;
        while (offset < bytes.length) {
            socket.setSoTimeout(remainingMs(deadline));
            int count = input.read(bytes, offset, bytes.length - offset);
            if (count < 0) throw new EOFException("LAN negotiation interrupted");
            offset += count;
        }
        return ByteBuffer.wrap(bytes);
    }

    private static LanTransport fallback(Socket socket, DataInputStream in,
                                         DataOutputStream out) throws IOException {
        if (in == null) {
            in = new DataInputStream(socket.getInputStream());
        }
        if (out == null) {
            out = new DataOutputStream(socket.getOutputStream());
        }
        socket.setSoTimeout(FIRST_VIDEO_TIMEOUT_MS);
        return new LanTransport(socket, in, null, out);
    }

    public boolean isDirect() {
        return direct;
    }

    public DataInputStream videoIn() {
        return videoInput;
    }

    int videoReceiveBufferBytes() {
        try {
            return direct ? videoChannel.socket().getReceiveBufferSize() : -1;
        } catch (IOException | SecurityException ignored) {
            return -1;
        }
    }

    // Snapshot of unread TCP bytes only. The authenticated stream's available()
    // reports just its current plaintext record, not the socket backlog.
    int pendingVideoBytes() {
        try {
            return direct ? videoChannel.socket().getInputStream().available() : -1;
        } catch (IOException | SecurityException ignored) {
            return -1;
        }
    }

    /** Returns null for the mixed fallback stream or when audio is disabled. */
    public DataInputStream audioIn() {
        return audioInput;
    }

    public DataOutputStream controlOut() {
        return controlOutput;
    }

    /** Allow encoder retries after the resolution, but bound the wait even if audio keeps arriving. */
    public void finishHandshake() throws IOException {
        finishHandshake(FIRST_FRAME_TIMEOUT_MS);
    }

    synchronized void finishHandshake(long firstFrameTimeoutMs) throws IOException {
        if (videoChannel != null) {
            videoChannel.socket().setSoTimeout(0);
        } else {
            forwarded.setSoTimeout(0);
        }
        if (!closed && !firstFrameReceived && firstFrameTimer == null) {
            firstFrameTimer = new Timer("scrcpy-first-video", true);
            firstFrameTimer.schedule(new TimerTask() {
                @Override
                public void run() {
                    synchronized (LanTransport.this) {
                        if (firstFrameTimer != null) {
                            close();
                        }
                    }
                }
            }, firstFrameTimeoutMs);
        }
    }

    /** A static screen may remain idle indefinitely once the first video frame has arrived. */
    public synchronized void onFirstVideoFrame() {
        firstFrameReceived = true;
        cancelFirstFrameTimer();
    }

    private void cancelFirstFrameTimer() {
        if (firstFrameTimer != null) {
            firstFrameTimer.cancel();
            firstFrameTimer = null;
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        cancelFirstFrameTimer();
        closeQuietly(audioChannel);
        closeQuietly(controlChannel);
        closeQuietly(videoChannel);
        closeQuietly(forwarded);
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

    /** One authenticated, encrypted, ordered byte stream. */
    static final class SecureChannel implements Closeable {
        private final Socket socket;
        private final StreamInput input;
        private final StreamOutput output;

        private SecureChannel(Socket socket, StreamInput input, StreamOutput output) {
            this.socket = socket;
            this.input = input;
            this.output = output;
        }

        static SecureChannel client(Socket socket, byte[] token, int channel, long deadline) throws IOException {
            return establish(socket, token, channel, true, deadline);
        }

        static SecureChannel server(Socket socket, byte[] token, int channel) throws IOException {
            return establish(socket, token, channel, false, System.nanoTime() + HANDSHAKE_TIMEOUT_MS * 1_000_000L);
        }

        private static SecureChannel establish(Socket socket, byte[] token, int channel,
                                               boolean client, long deadline) throws IOException {
            try {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                byte[] clientNonce = client ? randomBytes(NONCE_LENGTH) : new byte[NONCE_LENGTH];
                byte[] serverNonce = new byte[NONCE_LENGTH];
                if (client) {
                    writeHello(out, channel, clientNonce, hmac(token,
                            helloBytes(channel, clientNonce)));
                }
                byte[] proof = new byte[Mac.getInstance("HmacSHA256").getMacLength()];
                ByteBuffer hello = readMessage(socket, new byte[12 + NONCE_LENGTH + proof.length], deadline);
                expect(hello.getInt(), MAGIC, "LAN channel magic");
                expect(hello.getInt(), VERSION, "LAN channel version");
                expect(hello.getInt(), channel, "LAN channel id");
                hello.get(client ? serverNonce : clientNonce).get(proof);
                byte[] expected = hmac(token, client ? concat(helloBytes(channel, clientNonce), serverNonce)
                        : helloBytes(channel, clientNonce));
                if (!MessageDigest.isEqual(proof, expected)) {
                    throw new IOException("LAN channel authentication failed");
                }
                if (!client) {
                    serverNonce = randomBytes(NONCE_LENGTH);
                    writeHello(out, channel, serverNonce, hmac(token,
                            concat(helloBytes(channel, clientNonce), serverNonce)));
                }
                out.flush();
                byte[] key = deriveKey(token, channel, clientNonce, serverNonce);
                SecretKeySpec secretKey = new SecretKeySpec(key, "AES");
                Arrays.fill(key, (byte) 0);
                StreamInput streamInput = new StreamInput(in, secretKey, channel, client);
                StreamOutput streamOutput = new StreamOutput(out, secretKey, channel, client);
                return new SecureChannel(socket, streamInput, streamOutput);
            } catch (GeneralSecurityException e) {
                throw new IOException("LAN channel crypto setup failed", e);
            }
        }

        private static void writeHello(DataOutputStream out, int channel, byte[] nonce,
                                       byte[] proof) throws IOException {
            out.write(ByteBuffer.allocate(12 + nonce.length + proof.length)
                    .putInt(MAGIC).putInt(VERSION).putInt(channel).put(nonce).put(proof).array());
        }

        private static byte[] helloBytes(int channel, byte[] nonce) {
            byte[] result = new byte[8 + nonce.length];
            result[0] = (byte) (MAGIC >>> 24);
            result[1] = (byte) (MAGIC >>> 16);
            result[2] = (byte) (MAGIC >>> 8);
            result[3] = (byte) MAGIC;
            result[4] = (byte) (VERSION >>> 24);
            result[5] = (byte) (VERSION >>> 16);
            result[6] = (byte) (VERSION >>> 8);
            result[7] = (byte) VERSION;
            System.arraycopy(nonce, 0, result, 8, nonce.length);
            byte[] withChannel = new byte[result.length + 4];
            System.arraycopy(result, 0, withChannel, 0, 8);
            withChannel[8] = (byte) (channel >>> 24);
            withChannel[9] = (byte) (channel >>> 16);
            withChannel[10] = (byte) (channel >>> 8);
            withChannel[11] = (byte) channel;
            System.arraycopy(nonce, 0, withChannel, 12, nonce.length);
            return withChannel;
        }

        private static byte[] deriveKey(byte[] token, int channel, byte[] clientNonce,
                                        byte[] serverNonce) throws GeneralSecurityException {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(token);
            digest.update((byte) channel);
            digest.update(clientNonce);
            digest.update(serverNonce);
            digest.update(new byte[]{'s', 'c', 'r', 'c', 'p', 'y', '-', 'l', 'a', 'n', '-', '1'});
            return digest.digest();
        }

        private static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        }

        private static byte[] randomBytes(int length) {
            byte[] bytes = new byte[length];
            new SecureRandom().nextBytes(bytes);
            return bytes;
        }

        private static byte[] concat(byte[] a, byte[] b) {
            byte[] result = new byte[a.length + b.length];
            System.arraycopy(a, 0, result, 0, a.length);
            System.arraycopy(b, 0, result, a.length, b.length);
            return result;
        }

        InputStream input() {
            return input;
        }

        OutputStream output() {
            return output;
        }

        Socket socket() {
            return socket;
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class StreamInput extends InputStream {
        private final DataInputStream input;
        private final SecretKeySpec key;
        private final Cipher cipher;
        private final byte[] aad;
        private final ByteBuffer header = ByteBuffer.allocate(RECORD_HEADER);
        private byte[] ciphertext = new byte[1024];
        private byte[] pending;
        private int pendingOffset;

        StreamInput(DataInputStream input, SecretKeySpec key, int channel, boolean client) throws GeneralSecurityException {
            this.input = input;
            this.key = key;
            this.cipher = Cipher.getInstance("AES/GCM/NoPadding");
            this.aad = aad(channel, client ? 2 : 1);
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int count = read(one, 0, 1);
            return count < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (pending == null || pendingOffset >= pending.length) {
                pending = readRecord();
                pendingOffset = 0;
                if (pending == null) {
                    return -1;
                }
            }
            int count = Math.min(length, pending.length - pendingOffset);
            System.arraycopy(pending, pendingOffset, buffer, offset, count);
            pendingOffset += count;
            return count;
        }

        @Override
        public int available() {
            return pending == null ? 0 : pending.length - pendingOffset;
        }

        private byte[] readRecord() throws IOException {
            try {
                input.readFully(header.array());
            } catch (EOFException e) {
                return null;
            }
            int length = header.getInt(0);
            if (length <= 16 || length > MAX_RECORD + 16) {
                throw new IOException("Invalid LAN record");
            }
            if (length > ciphertext.length) ciphertext = new byte[MAX_RECORD + 16];
            input.readFully(ciphertext, 0, length);
            try {
                cipher.init(Cipher.DECRYPT_MODE, key,
                        new GCMParameterSpec(GCM_TAG_BITS, header.array(), 4, GCM_NONCE_LENGTH));
                cipher.updateAAD(aad);
                return cipher.doFinal(ciphertext, 0, length);
            } catch (GeneralSecurityException e) {
                throw new IOException("Invalid LAN record authentication", e);
            }
        }
    }

    private static final class StreamOutput extends OutputStream {
        private final DataOutputStream output;
        private final SecretKeySpec key;
        private final Cipher cipher;
        private final byte[] aad;
        private final SecureRandom random = new SecureRandom();
        private ByteBuffer record = ByteBuffer.allocate(1024);

        StreamOutput(DataOutputStream output, SecretKeySpec key, int channel, boolean client) throws GeneralSecurityException {
            this.output = output;
            this.key = key;
            this.cipher = Cipher.getInstance("AES/GCM/NoPadding");
            this.aad = aad(channel, client ? 1 : 2);
        }

        @Override
        public synchronized void write(int value) throws IOException {
            byte[] one = new byte[]{(byte) value};
            write(one, 0, 1);
        }

        @Override
        public synchronized void write(byte[] buffer, int offset, int length) throws IOException {
            while (length > 0) {
                int count = Math.min(length, MAX_RECORD);
                writeRecord(buffer, offset, count);
                offset += count;
                length -= count;
            }
        }

        private void writeRecord(byte[] buffer, int offset, int count) throws IOException {
            byte[] nonce = new byte[GCM_NONCE_LENGTH];
            random.nextBytes(nonce);
            try {
                cipher.init(Cipher.ENCRYPT_MODE, key,
                        new GCMParameterSpec(GCM_TAG_BITS, nonce));
                cipher.updateAAD(aad);
                // Keep TCP_NODELAY without sending separate tiny length and nonce writes.
                int size = RECORD_HEADER + cipher.getOutputSize(count);
                if (size > record.capacity()) record = ByteBuffer.allocate(Math.max(size, record.capacity() * 2));
                int length = cipher.doFinal(buffer, offset, count, record.array(), RECORD_HEADER);
                record.putInt(0, length);
                System.arraycopy(nonce, 0, record.array(), 4, nonce.length);
                output.write(record.array(), 0, RECORD_HEADER + length);
            } catch (GeneralSecurityException e) {
                throw new IOException("LAN record encryption failed", e);
            }
        }

        @Override
        public synchronized void flush() throws IOException {
            output.flush();
        }
    }

    private static byte[] aad(int channel, int direction) {
        return new byte[]{(byte) MAGIC, (byte) VERSION, (byte) channel, (byte) direction};
    }
}
