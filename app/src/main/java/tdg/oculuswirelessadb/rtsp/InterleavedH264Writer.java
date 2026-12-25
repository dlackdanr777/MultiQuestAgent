package tdg.oculuswirelessadb.rtsp;

import java.io.IOException;
import java.io.OutputStream;

/** One per RTSP client. Writes and PLAY sequence reads share the server transmission lock.
 * The synchronous socket consumes the slice before the next packet reuses it.
 */
final class InterleavedH264Writer {
    private static final int PREFIX = 4;
    private static final int PAYLOAD = PREFIX + 12;
    private final OutputStream output;
    private final byte[] packet;
    private final int limit;
    private final int payloadType;
    private int sequence;

    InterleavedH264Writer(OutputStream output, int channel, int payloadType,
                          int limit, int sequence, int ssrc) {
        if (limit < 3 || limit > 65535 - 12) {
            throw new IllegalArgumentException("Invalid RTP payload limit");
        }
        this.output = output;
        this.payloadType = payloadType;
        this.limit = limit;
        this.sequence = sequence;
        packet = new byte[PAYLOAD + limit];
        packet[0] = '$';
        packet[1] = (byte) channel;
        packet[4] = (byte) 0x80;
        putInt(12, ssrc);
    }

    int nextSequence() {
        return sequence;
    }

    void writeNal(byte[] nal, long timestamp, boolean marker) throws IOException {
        writeSuffix(nal, 0, timestamp, marker);
    }

    void writeSuffix(byte[] nal, int start, long timestamp, boolean marker) throws IOException {
        if (start < 0 || start > nal.length) throw new IndexOutOfBoundsException();
        int size = nal.length - start;
        if (size == 0) return;
        putInt(8, (int) timestamp);
        if (size <= limit) {
            System.arraycopy(nal, start, packet, PAYLOAD, size);
            emit(size, marker);
            return;
        }
        packet[PAYLOAD] = (byte) ((nal[start] & 0x60) | 28);
        for (int offset = start + 1; offset < nal.length; ) {
            int count = Math.min(limit - 2, nal.length - offset);
            boolean last = offset + count == nal.length;
            packet[PAYLOAD + 1] = (byte) ((nal[start] & 31)
                    | (offset == start + 1 ? 128 : 0) | (last ? 64 : 0));
            System.arraycopy(nal, offset, packet, PAYLOAD + 2, count);
            emit(count + 2, marker && last);
            offset += count;
        }
    }

    private void emit(int size, boolean marker) throws IOException {
        int length = 12 + size;
        packet[2] = (byte) (length >>> 8);
        packet[3] = (byte) length;
        packet[5] = (byte) (payloadType | (marker ? 128 : 0));
        packet[6] = (byte) (sequence >>> 8);
        packet[7] = (byte) sequence;
        output.write(packet, 0, PREFIX + length);
        output.flush();
        sequence = (sequence + 1) & 0xffff;
    }

    private void putInt(int offset, int value) {
        packet[offset] = (byte) (value >>> 24);
        packet[offset + 1] = (byte) (value >>> 16);
        packet[offset + 2] = (byte) (value >>> 8);
        packet[offset + 3] = (byte) value;
    }
}
