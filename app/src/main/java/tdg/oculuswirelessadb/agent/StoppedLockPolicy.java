package tdg.oculuswirelessadb.agent;

/** Guarded by KeepAliveController. Never infer a manual stop from missing traffic. */
final class StoppedLockPolicy {
    static final int KEEP = 0, WIFI = 1, BOTH = 2;
    private static final long QUIET_MS = 120_000L;
    private long since = -1, previous = -1, revision = -1, pinned = -1;

    void reset() {
        since = previous = revision = -1;
    }

    void pin(long generation) {
        reset();
        pinned = generation;
    }

    void clear() {
        reset();
        pinned = -1;
    }

    int decide(long now, long generation, String profile, boolean manual, boolean stopped,
               int clients, boolean alive, boolean cleanup, boolean interactive, boolean idle,
               boolean launchProtected) {
        boolean eco = "eco".equals(profile);
        if (generation < 0 || now < 0 || pinned == generation || (!eco && !"balanced".equals(profile))
                || !manual || !stopped || clients != 0 || alive || cleanup || !interactive
                || idle || launchProtected) {
            reset();
            return KEEP;
        }
        // An interrupted watchdog, changed intent or clock reset needs a fresh quiet window.
        if (generation != revision || since < 0 || now < previous || now - previous > 25_000L) {
            since = now;
            revision = generation;
        }
        previous = now;
        if (now - since < QUIET_MS) return KEEP;
        return eco ? BOTH : WIFI;
    }
}
