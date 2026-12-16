package jobrunner;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** Helpers for building jobs in tests. */
final class TestJobs {
    static final Duration LONG_TIMEOUT = Duration.ofSeconds(30);

    private TestJobs() {}

    static Job job(String id, Callable<Void> task, String... dependsOn) {
        return new Job(id, task, List.of(dependsOn), 0, LONG_TIMEOUT);
    }

    static Job job(String id, Callable<Void> task, int retries, Duration timeout, String... dependsOn) {
        return new Job(id, task, List.of(dependsOn), retries, timeout);
    }

    static Callable<Void> noop() {
        return () -> null;
    }

    static Callable<Void> sleep(long millis) {
        return () -> {
            Thread.sleep(millis);
            return null;
        };
    }

    static Callable<Void> fail(String message) {
        return () -> {
            throw new IllegalStateException(message);
        };
    }

    /** Blocks until interrupted, i.e. until the runner cancels it. */
    static Callable<Void> blockForever() {
        return () -> {
            new CountDownLatch(1).await();
            return null;
        };
    }

    /** Counts its calls, failing the first {@code failures} of them. */
    static Callable<Void> flaky(int failures, AtomicInteger calls) {
        return () -> {
            if (calls.incrementAndGet() <= failures) {
                throw new IllegalStateException("transient failure #" + calls.get());
            }
            return null;
        };
    }
}
