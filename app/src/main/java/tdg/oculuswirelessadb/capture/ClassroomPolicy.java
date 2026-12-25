package tdg.oculuswirelessadb.capture;

/** One live display lease. Only successful picture writes and Manager requests can extend it. */
final class ClassroomPolicy {
    static final int WIDTH = 800, HEIGHT = 448, FPS = 8, BITRATE = 500000;
    static final long LIMIT = 120000L, FRESH = 30000L;
    static boolean canReduce(String mode, String power, String cadence, int w, int h, int fps, int bps) {
        return ("auto".equals(mode) || "stream".equals(mode))
            && "balanced".equals(power) && "full".equals(cadence)
            && w == 960 && h == 540 && fps == 10 && bps == 700000;
    }

    private int generation = -1;
    private long until, previous;
    void clear() { generation = -1; until = previous = 0; }

    // Positive: acquire with OS deadline. Negative: retain existing lock only. Zero: release.
    long sample(long now, int stream, boolean eligible, boolean connected, long manager,
                int players, long sent, boolean held) {
        if (!eligible || now <= 0 || stream < 0 || now < previous) {
            clear();
            return 0;
        }
        if (generation != stream || now >= until) clear();
        previous = now;
        long evidence = Math.min(manager, sent);
        if (connected && players > 0 && evidence > 0 && manager <= now && sent <= now
                && now - evidence <= FRESH) {
            generation = stream;
            until = evidence + LIMIT;
            return until - now;
        }
        if (held && generation == stream && until > now) return -1;
        clear();
        return 0;
    }
}
