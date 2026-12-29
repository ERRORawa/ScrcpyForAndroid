package org.server.scrcpy;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Package-private authenticated encrypted stream used by the LAN transport. */
final class LanSecureChannel implements Closeable {

    static final int MAGIC = 0x53434c4e;
    static final int VERSION = 1;
    static final int CHANNEL_VIDEO = 1;
    static final int CHANNEL_CONTROL = 2;
    static final int CHANNEL_AUDIO = 3;
    static final int TOKEN_LENGTH = 32;
    static final int NONCE_LENGTH = 32;
    static final int MAX_RECORD = 64 * 1024;
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_NONCE_LENGTH = 12;
    private static final int RECORD_HEADER = 4 + GCM_NONCE_LENGTH;

    private final Socket socket;
    private final StreamInput input;
    private final StreamOutput output;

    private LanSecureChannel(Socket socket, StreamInput input, StreamOutput output) {
        this.socket = socket;
        this.input = input;
        this.output = output;
    }

    static LanSecureChannel accept(Socket socket, byte[] token, int channel, long deadline) throws IOException {
        try {
            socket.setTcpNoDelay(true);
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            byte[] clientNonce = new byte[NONCE_LENGTH];
            byte[] proof = new byte[Mac.getInstance("HmacSHA256").getMacLength()];
            ByteBuffer hello = ByteBuffer.wrap(LanServerTransport.readMessage(socket,
                    12 + clientNonce.length + proof.length, deadline, false));
            expect(hello.getInt(), MAGIC, "LAN channel magic");
            expect(hello.getInt(), VERSION, "LAN channel version");
            expect(hello.getInt(), channel, "LAN channel id");
            hello.get(clientNonce).get(proof);
            byte[] expected = hmac(token, helloBytes(channel, clientNonce));
            if (!MessageDigest.isEqual(proof, expected)) {
                throw new IOException("LAN channel authentication failed");
            }
            byte[] serverNonce = randomBytes(NONCE_LENGTH);
            writeHello(out, channel, serverNonce, hmac(token,
                    concat(helloBytes(channel, clientNonce), serverNonce)));
            out.flush();

            byte[] key = deriveKey(token, channel, clientNonce, serverNonce);
            SecretKeySpec secretKey = new SecretKeySpec(key, "AES");
            Arrays.fill(key, (byte) 0);
            return new LanSecureChannel(socket,
                    new StreamInput(in, secretKey, channel),
                    new StreamOutput(out, secretKey, channel));
        } catch (GeneralSecurityException e) {
            throw new IOException("LAN channel crypto setup failed", e);
        }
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

    private static void expect(int actual, int expected, String message) throws IOException {
        if (actual != expected) {
            throw new IOException(message);
        }
    }

    private static void writeHello(DataOutputStream out, int channel, byte[] nonce,
                                   byte[] proof) throws IOException {
        out.write(ByteBuffer.allocate(12 + nonce.length + proof.length)
                .putInt(MAGIC).putInt(VERSION).putInt(channel).put(nonce).put(proof).array());
    }

    private static byte[] helloBytes(int channel, byte[] nonce) {
        byte[] result = new byte[12 + nonce.length];
        result[0] = (byte) (MAGIC >>> 24);
        result[1] = (byte) (MAGIC >>> 16);
        result[2] = (byte) (MAGIC >>> 8);
        result[3] = (byte) MAGIC;
        result[4] = (byte) (VERSION >>> 24);
        result[5] = (byte) (VERSION >>> 16);
        result[6] = (byte) (VERSION >>> 8);
        result[7] = (byte) VERSION;
        result[8] = (byte) (channel >>> 24);
        result[9] = (byte) (channel >>> 16);
        result[10] = (byte) (channel >>> 8);
        result[11] = (byte) channel;
        System.arraycopy(nonce, 0, result, 12, nonce.length);
        return result;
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

    private static final class StreamInput extends InputStream {
        private final DataInputStream input;
        private final SecretKeySpec key;
        private final Cipher cipher;
        private final byte[] aad;
        private final ByteBuffer header = ByteBuffer.allocate(RECORD_HEADER);
        private byte[] ciphertext = new byte[1024];
        private byte[] pending;
        private int pendingOffset;

        StreamInput(DataInputStream input, SecretKeySpec key, int channel) throws GeneralSecurityException {
            this.input = input;
            this.key = key;
            this.cipher = Cipher.getInstance("AES/GCM/NoPadding");
            this.aad = aad(channel, 1);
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

        StreamOutput(DataOutputStream output, SecretKeySpec key, int channel) throws GeneralSecurityException {
            this.output = output;
            this.key = key;
            this.cipher = Cipher.getInstance("AES/GCM/NoPadding");
            this.aad = aad(channel, 2);
        }

        @Override
        public synchronized void write(int value) throws IOException {
            write(new byte[]{(byte) value}, 0, 1);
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
