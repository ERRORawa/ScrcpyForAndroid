package org.server.scrcpy;

import android.media.MediaCodec;

import org.server.scrcpy.model.MediaPacket;
import org.server.scrcpy.model.VideoPacket;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;

/** Frames media packets and locks a multiplexed stream only during the write. */
final class MediaPacketWriter {
    private static final int HEADER_SIZE = 10; // type, flags, presentation time
    private static final int DATA_OFFSET = 4 + HEADER_SIZE;

    private final OutputStream output;
    private final byte type;
    private final Packet reusable = new Packet();
    private boolean finished;

    // The direct video queue owns one of these per outstanding frame. The other
    // streams continue to reuse a single packet, with the same wire format.
    static final class Packet {
        private ByteBuffer bytes = ByteBuffer.allocate(1024);
        private int flags;

        int size() {
            return bytes.limit();
        }

        int capacity() {
            return bytes.capacity();
        }

        int flags() {
            return flags;
        }
    }

    MediaPacketWriter(OutputStream output, MediaPacket.Type type) {
        this.output = output;
        this.type = type.getType();
    }

    // Audio and video use the same wire values, including the precedence of combined flags.
    private static byte wireFlag(int flags) {
        if ((flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
            return VideoPacket.Flag.END.getFlag();
        }
        if ((flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
            return VideoPacket.Flag.KEY_FRAME.getFlag();
        }
        return (flags == 0 ? VideoPacket.Flag.FRAME : VideoPacket.Flag.CONFIG).getFlag();
    }

    void write(ByteBuffer data, int offset, int size, long presentationTimeUs, int flags) throws IOException {
        prepare(reusable, data, offset, size, presentationTimeUs, flags);
        write(reusable);
    }

    void prepare(Packet packet, ByteBuffer data, int offset, int size, long presentationTimeUs, int flags) {
        int length = DATA_OFFSET + size;
        if (length > packet.bytes.capacity()) {
            packet.bytes = ByteBuffer.allocate(Math.max(length, packet.bytes.capacity() * 2));
        }
        packet.flags = flags;
        ByteBuffer bytes = packet.bytes;
        bytes.clear();
        bytes.limit(length);
        bytes.putInt(HEADER_SIZE + size);
        bytes.put(type);
        bytes.put(wireFlag(flags));
        bytes.putLong(presentationTimeUs);
        if (size > 0) {
            data.limit(offset + size);
            data.position(offset);
            data.get(bytes.array(), DATA_OFFSET, size);
        }
    }

    void write(Packet packet) throws IOException {
        try {
            synchronized (output) {
                output.write(packet.bytes.array(), 0, packet.size());
            }
            finished = (packet.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
        } catch (IOException e) {
            finished = true; // Never append an END header after a partial packet.
            throw e;
        }
    }

    void finish() throws IOException {
        if (!finished) {
            write(ByteBuffer.allocate(0), 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
        }
    }
}
