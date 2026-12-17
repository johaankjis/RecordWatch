package dev.johaan.recordwatch.edgar;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Token bucket holding a single token, so idle time never accumulates into a burst. Grants are
 * spaced from the moment the previous one was actually made, not from when it was scheduled.
 */
final class TokenBucket {
    interface Sleeper {
        void sleep(long nanos) throws InterruptedException;
    }

    private final ReentrantLock lock = new ReentrantLock(true);
    private final long refillNanos;
    private final LongSupplier nanoClock;
    private final Sleeper sleeper;
    private long availableAt;

    TokenBucket(double tokensPerSecond, LongSupplier nanoClock, Sleeper sleeper) {
        this.refillNanos = (long) Math.ceil(TimeUnit.SECONDS.toNanos(1) / tokensPerSecond);
        this.nanoClock = nanoClock;
        this.sleeper = sleeper;
        this.availableAt = nanoClock.getAsLong();
    }

    void acquire() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            long now = nanoClock.getAsLong();
            // Compare by difference: System.nanoTime values may be negative or wrap.
            while (availableAt - now > 0) {
                sleeper.sleep(availableAt - now);
                now = nanoClock.getAsLong();
            }
            availableAt = now + refillNanos;
        } finally {
            lock.unlock();
        }
    }
}
