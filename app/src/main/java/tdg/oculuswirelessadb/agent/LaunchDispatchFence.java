package tdg.oculuswirelessadb.agent;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.CountDownLatch;

/** One winner between Main Looper delivery and cancellation before delivery. */
public final class LaunchDispatchFence {
    private static final int OPEN = 0;
    private static final int SENDING = 1;
    private static final int CLOSED = 2;
    private final AtomicInteger state = new AtomicInteger(OPEN);
    private final CountDownLatch completion = new CountDownLatch(1);
    private final AtomicLong generation;
    private final long expected;

    public LaunchDispatchFence(AtomicLong generation, long expected) {
        this.generation = generation;
        this.expected = expected;
    }

    public boolean beginSend() {
        if (generation.get() != expected) {
            return false;
        }
        if (!state.compareAndSet(OPEN, SENDING)) {
            return false;
        }
        if (generation.get() != expected) {
            finishSend();
            return false;
        }
        return true;
    }

    public void finishSend() {
        if (state.compareAndSet(SENDING, CLOSED)) {
            completion.countDown();
        }
    }

    public boolean cancelBeforeSend() {
        if (!state.compareAndSet(OPEN, CLOSED)) {
            return false;
        }
        completion.countDown();
        return generation.get() == expected;
    }

    public void cancelAndAwait() {
        if (state.compareAndSet(OPEN, CLOSED)) {
            completion.countDown();
            return;
        }
        if (state.get() != SENDING) {
            return;
        }
        try {
            completion.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "Interrupted waiting for launch dispatch",
                    ex);
        }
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
