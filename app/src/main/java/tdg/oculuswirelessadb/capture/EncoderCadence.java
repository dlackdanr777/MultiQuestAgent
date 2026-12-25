package tdg.oculuswirelessadb.capture;

/** One stream generation. Clock values are elapsedRealtime milliseconds. */
final class EncoderCadence {
    final int generation;
    volatile String codecName = "unknown";
    volatile String codecKind = "unknown";
    volatile String selection = "default";
    volatile int width, height, bitrate;
    volatile String classroom = "original";
    volatile long sentAt;
    volatile long borrowedUnits;
    volatile long avoidedPayloadBytes;
    private long first = -1, last = -1, key = -1, frames, keys, skipped, requested;
    private long sampleStart = -1, sampleFrames, sampleEnd = -1;
    private double fps = -1;
    private int target;
    private String cap = "pending";

    EncoderCadence(int generation) {
        this.generation = generation;
    }

    synchronized void configured(int target, String cap) {
        this.target = target;
        this.cap = cap;
    }

    // Nonempty video buffers only. Exclude config and cached RTSP replays.
    synchronized void output(long now, boolean sync) {
        if (now < 0 || now < last) return;
        if (first < 0) first = now;
        last = now;
        frames++;
        if (sync) {
            key = now;
            keys++;
        }
        if (sampleStart < 0 || now - sampleStart >= 5000) {
            if (sampleStart >= 0) {
                fps = 1000.0 * (frames - sampleFrames) / (now - sampleStart);
                sampleEnd = now;
            }
            sampleStart = now;
            sampleFrames = frames;
        }
    }

    // Only the periodic job calls this. Never extend the original deadline
    // by a full period when a sync frame is already close to expiring.
    synchronized long deferMs(long now, long interval) {
        if (key < 0 || now < last || now - last >= 1000 || now - key >= interval) return 0;
        skipped++;
        return interval - (now - key);
    }

    synchronized void sent() {
        requested++;
    }

    synchronized Snapshot snapshot(long now) {
        double recent = sampleEnd >= 0 && now >= last && now - last < 1000
                && now - sampleEnd < 6000 ? fps : -1;
        return new Snapshot(target, cap, frames, keys, skipped, requested, recent,
                key < 0 || now < key ? -1 : now - key, first < 0 ? 0 : last - first);
    }

    static final class Snapshot {
        final int target;
        final String cap;
        final long frames, keys, skipped, requested, keyAgeMs, spanMs;
        final double fps;

        Snapshot(int target, String cap, long frames, long keys, long skipped,
                 long requested, double fps, long keyAgeMs, long spanMs) {
            this.target = target;
            this.cap = cap;
            this.frames = frames;
            this.keys = keys;
            this.skipped = skipped;
            this.requested = requested;
            this.fps = fps;
            this.keyAgeMs = keyAgeMs;
            this.spanMs = spanMs;
        }
    }
}
