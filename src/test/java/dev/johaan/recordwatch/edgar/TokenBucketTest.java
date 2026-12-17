package dev.johaan.recordwatch.edgar;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TokenBucketTest {
    private static final long INTERVAL = TimeUnit.MILLISECONDS.toNanos(125);

    // Starts negative: System.nanoTime is allowed to be.
    private final AtomicLong clock = new AtomicLong(-1_000_000);
    private final List<Long> sleeps = new ArrayList<>();
    private final TokenBucket bucket = new TokenBucket(8, clock::get, nanos -> {
        sleeps.add(nanos);
        clock.addAndGet(nanos);
    });

    @Test
    void spacesConsecutiveGrants() throws InterruptedException {
        bucket.acquire();
        bucket.acquire();
        bucket.acquire();

        assertThat(sleeps).containsExactly(INTERVAL, INTERVAL);
    }

    @Test
    void idleTimeDoesNotAccumulateIntoABurst() throws InterruptedException {
        bucket.acquire();
        clock.addAndGet(TimeUnit.SECONDS.toNanos(60));
        bucket.acquire();
        bucket.acquire();

        assertThat(sleeps).containsExactly(INTERVAL);
    }

    @Test
    void waitsOnlyForTheRemainderOfTheInterval() throws InterruptedException {
        bucket.acquire();
        clock.addAndGet(INTERVAL - 7);
        bucket.acquire();

        assertThat(sleeps).containsExactly(7L);
    }

    @Test
    void concurrentCallersShareTheRate() throws Exception {
        TokenBucket real = new TokenBucket(8, System::nanoTime, TimeUnit.NANOSECONDS::sleep);
        List<Long> grants = new CopyOnWriteArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            long start = System.nanoTime();
            List<Future<?>> tasks = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                tasks.add(pool.submit(() -> {
                    real.acquire();
                    grants.add(System.nanoTime() - start);
                    return null;
                }));
            }
            for (Future<?> task : tasks) {
                task.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(grants.stream().mapToLong(Long::longValue).max().orElseThrow())
                .isGreaterThanOrEqualTo(4 * INTERVAL);
    }

    @Test
    void interruptedCallerStopsWaiting() {
        Thread.currentThread().interrupt();

        assertThatThrownBy(bucket::acquire).isInstanceOf(InterruptedException.class);
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }
}
