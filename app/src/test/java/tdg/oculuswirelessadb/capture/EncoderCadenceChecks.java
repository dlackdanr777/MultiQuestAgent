package tdg.oculuswirelessadb.capture;

public final class EncoderCadenceChecks {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void windows() {
        for (int rate : new int[] {5, 8, 10, 15, 30, 60, 90}) {
            EncoderCadence meter = new EncoderCadence(2);
            meter.configured(10, "requested");
            check(meter.snapshot(0).fps < 0);
            for (int i = 0; i <= rate * 10; i++) {
                meter.output(i * 1000L / rate, i % (rate * 3) == 0);
            }
            EncoderCadence.Snapshot s = meter.snapshot(10000);
            check(s.fps == rate && s.spanMs == 10000 && s.frames == rate * 10 + 1);
            check(s.target == 10 && s.keys == 4 && s.keyAgeMs == 1000);
            check(meter.snapshot(11000).fps < 0);
        }
    }

    public static void recovery() {
        EncoderCadence m = new EncoderCadence(1);
        check(m.deferMs(0, 3500) == 0);
        m.output(0, false);
        check(m.deferMs(100, 3500) == 0);
        m.output(200, true);
        m.output(1000, false);
        check(m.deferMs(1100, 3500) == 2600);
        check(m.deferMs(2000, 3500) == 0);
        m.output(3699, false);
        check(m.deferMs(3699, 3500) == 1);
        check(m.deferMs(3700, 3500) == 0);
        m.sent();
        m.output(3800, true);
        m.output(5, true);
        check(m.snapshot(3900).keyAgeMs == 100);
        check(m.snapshot(3900).requested == 1 && m.snapshot(3900).skipped == 2);
        EncoderCadence next = new EncoderCadence(2);
        next.configured(10, "fallback");
        m.output(4000, true);
        check(next.snapshot(4000).frames == 0 && next.deferMs(4000, 3500) == 0);
        check(next.snapshot(4000).cap.equals("fallback"));
    }

    public static void classroom() {
        // Idealized 100 minutes at 10 fps. Sync every 3 seconds, then missing for 15 s.
        EncoderCadence m = new EncoderCadence(3);
        long due = 500;
        int sent = 0;
        for (int t = 0; t < 6000000; t += 100) {
            m.output(t, t % 3000 == 0 && t < 5985000);
            if (t >= due) {
                long wait = m.deferMs(t, 3500);
                if (wait == 0) {
                    check(t >= 5985000);
                    if (sent == 0) check(t == 5985500);
                    sent++;
                    m.sent();
                    wait = 3500;
                }
                due = t + wait;
            }
        }
        check(sent == 5 && m.snapshot(6000000).frames == 60000);
    }

    public static void main(String[] args) {
        windows();
        recovery();
        classroom();
        System.out.println("PASS windows, recovery, synthetic 60000 frames");
    }
}
