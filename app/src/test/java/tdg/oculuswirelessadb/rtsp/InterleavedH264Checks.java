package tdg.oculuswirelessadb.rtsp;

import java.io.*;
import java.util.Arrays;
import java.util.Random;

/** Runs under JUnit or directly on a Java 8+ host. No Android/network dependencies. */
public final class InterleavedH264Checks {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static final class Sink extends OutputStream {
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        byte[] first;
        int writes, flushes, fail;
        boolean discard;

        public void write(int b) { throw new AssertionError("scalar write"); }
        public void write(byte[] b, int start, int size) throws IOException {
            if (first == null) first = b;
            check(b == first && b.length == 1216 && start == 0 && size <= b.length);
            check(b[0] == 36 && size == 4 + ((b[2] & 255) << 8) + (b[3] & 255));
            if (++writes == fail) throw new IOException("write");
            if (!discard) data.write(b, start, size);
        }
        public void flush() throws IOException {
            if (++flushes == -fail) throw new IOException("flush");
        }
    }

    // Independent big-endian reference for the previous FU-A -> RTP -> TCP path.
    private static int reference(DataOutputStream out, int seq, int ssrc, byte[] nal,
                                 long time, boolean marker) throws IOException {
        boolean split = nal.length > 1200;
        int pos = split ? 1 : 0;
        while (pos < nal.length) {
            int n = Math.min(nal.length - pos, split ? 1198 : 1200);
            boolean end = pos + n == nal.length;
            out.writeInt(0x24000000 | (12 + n + (split ? 2 : 0)));
            out.writeShort(end && marker ? 0x80e0 : 0x8060);
            out.writeShort(seq++);
            out.writeInt((int) time);
            out.writeInt(ssrc);
            if (split) {
                out.writeByte((nal[0] & 96) + 28);
                out.writeByte((nal[0] & 31) + (pos == 1 ? 128 : 0) + (end ? 64 : 0));
            }
            out.write(nal, pos, n);
            pos += n;
        }
        return seq;
    }

    public static void parity() throws IOException {
        Random random = new Random(609);
        int[] sizes = {0, 1, 2, 1198, 1199, 1200, 1201, 2396, 2397, 2398, 65536, 250000, 3};
        Sink[] sinks = {new Sink(), new Sink()};
        int[] seq = {65535, 0};
        int[] ssrc = {0x89abcdef, 0x01020304};
        InterleavedH264Writer[] writers = new InterleavedH264Writer[2];
        for (int j = 0; j < 2; j++)
            writers[j] = new InterleavedH264Writer(sinks[j], 0, 96, 1200, seq[j], ssrc[j]);
        for (int i = 0; i < 10000; i++) {
            int j = i % 2;
            Sink sink = sinks[j];
            int index = i / 4;
            byte[] nal = new byte[index < sizes.length ? sizes[index] : random.nextInt(16000)];
            random.nextBytes(nal);
            byte[] original = nal.clone();
            long time = i < 16 ? -1L : random.nextLong();
            boolean mark = i % 4 < 2;
            ByteArrayOutputStream expected = new ByteArrayOutputStream();
            int end = reference(new DataOutputStream(expected), seq[j], ssrc[j], nal, time, mark);
            int start = sink.writes;
            writers[j].writeNal(nal, time, mark);
            check(Arrays.equals(nal, original) && Arrays.equals(expected.toByteArray(), sink.data.toByteArray()));
            check(sink.flushes == sink.writes && sink.writes - start == end - seq[j]);
            seq[j] = end & 65535;
            check(writers[j].nextSequence() == seq[j]);
            sink.data.reset();
        }
        check(sinks[0].first != sinks[1].first);
    }

    public static void failure() {
        for (int fail : new int[] {1, -1, 2, -2}) {
            Sink sink = new Sink();
            sink.fail = fail;
            InterleavedH264Writer writer = new InterleavedH264Writer(sink, 0, 96, 1200, 65535, 1);
            try {
                writer.writeNal(new byte[5000], 0, true);
                throw new AssertionError();
            } catch (IOException expected) {
                check(sink.writes == Math.abs(fail));
                check(writer.nextSequence() == (Math.abs(fail) == 1 ? 65535 : 0));
            }
        }
    }

    public static void steady() throws IOException {
        Sink sink = new Sink();
        sink.discard = true;
        InterleavedH264Writer writer = new InterleavedH264Writer(sink, 0, 96, 1200, 0, 1);
        byte[] nal = new byte[8750];
        nal[0] = 0x41;
        for (int i = 0; i < 60000; i++) writer.writeNal(nal, i * 9000L, true);
        check(sink.writes == 480000 && sink.flushes == sink.writes);
        check(writer.nextSequence() == (480000 & 65535));
        System.out.println("Synthetic: NAL=60000 writes=" + sink.writes + " distinctBuffers=1");
    }

    public static void main(String[] args) throws IOException {
        parity();
        failure();
        steady();
        System.out.println("PASS 10000 differential cases, 4 injected failures, steady stream");
    }
}
