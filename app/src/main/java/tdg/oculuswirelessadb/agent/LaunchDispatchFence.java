package tdg.oculuswirelessadb.agent;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** One winner between Main Looper delivery and cancellation before delivery. */
public final class LaunchDispatchFence {
    private final AtomicBoolean open = new AtomicBoolean(true);
    private final AtomicLong generation;
    private final long expected;

    public LaunchDispatchFence(AtomicLong generation, long expected) {
        this.generation = generation;
        this.expected = expected;
    }

    public boolean beginSend() {
        return generation.get() == expected &&
                open.compareAndSet(true, false);
    }

    public boolean cancelBeforeSend() {
        return open.compareAndSet(true, false) &&
                generation.get() == expected;
    }

    static final class Receipt {
        private final String id;
        private final String target;
        private final long version;
        private final long failedAt;

        Receipt(String id, String target, long version, long failedAt) {
            this.id = id;
            this.target = target;
            this.version = version;
            this.failedAt = failedAt;
        }

        boolean claim(
                String operationId,
                String packageName,
                long now,
                AtomicLong counter) {
            return id.equals(operationId) &&
                    target.equals(packageName) &&
                    now >= failedAt &&
                    now - failedAt < 60_000L &&
                    counter.compareAndSet(version, version + 1);
        }

        long claimedVersion() {
            return version + 1;
        }
    }
}
