package tdg.oculuswirelessadb.rtsp;

/**
 * A positive result borrows only a suffix of this access unit during synchronous send.
 * Never retain it in the replay cache. Uncertain formats stay on the original parser.
 */
final class SingleAvcNal {
    private SingleAvcNal() {}

    static int payloadOffset(byte[] data, boolean keyFrame) {
        if (keyFrame || data.length < 4 || data[0] != 0 || data[1] != 0) return -1;
        int offset;
        if (data[2] == 1) {
            // 00 00 01 xx can also be a four-byte length. Leave ambiguity to the old parser.
            if (256 + (data[3] & 255) == data.length - 4) return -1;
            offset = 3;
        } else if (data[2] == 0 && data[3] == 1) {
            offset = 4;
        } else if (((data[2] & 255) * 256 + (data[3] & 255)) == data.length - 4) {
            offset = 4;
            // The original parser also scans *across* the length prefix.
            if (data[3] == 0) return -1;
        } else {
            return -1;
        }
        if (offset >= data.length) return -1;
        int type = data[offset] & 31;
        if (type < 1 || type > 4 || (data[offset] & 128) != 0) return -1;
        for (int i = offset; i <= data.length - 3; i++) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) return -1;
        }
        return offset;
    }
}
