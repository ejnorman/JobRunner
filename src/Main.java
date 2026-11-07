import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

public class Main {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    public static void main(String[] args) throws InterruptedException {
        int threads = args.length > 0 ? Integer.parseInt(args[0]) : 4;

        // Hardcoded for now; a config file replaces this in a later step.
        List<Job> jobs = List.of(
                new Job("build",        sleep(500),        List.of(),              0, TIMEOUT),
                new Job("test",         sleep(800),        List.of("build"),       1, TIMEOUT),
                new Job("lint",         sleep(600),        List.of("build"),       0, TIMEOUT),
                new Job("deploy",       sleep(100),        List.of("test", "lint"), 0, TIMEOUT),
                new Job("docs",         fail("docs generator crashed"), List.of(), 0, TIMEOUT),
                new Job("publish-docs", sleep(100),        List.of("docs"),        0, TIMEOUT)
        );

        System.out.println("--- Sequential ---");
        long start = System.nanoTime();
        Map<String, JobStatus> sequential = new SequentialRunner().run(jobs);
        System.out.printf("Took %d ms: %s%n%n", (System.nanoTime() - start) / 1_000_000, sequential);

        System.out.println("--- Concurrent (" + threads + " threads) ---");
        start = System.nanoTime();
        Map<String, JobStatus> concurrent = new ConcurrentRunner(threads).run(jobs);
        System.out.printf("Took %d ms: %s%n", (System.nanoTime() - start) / 1_000_000, concurrent);
        System.out.println("Same results as sequential: " + sequential.equals(concurrent));

        System.out.println();
        // One thread on purpose: "quick" waits in the queue for ~1 s behind
        // "slow-api", which must not count against its own 1 s timeout.
        System.out.println("--- Timeouts (1 thread) ---");
        List<Job> timeoutJobs = List.of(
                new Job("slow-api", sleep(3000), List.of(),           0, Duration.ofSeconds(1)),
                new Job("report",   sleep(100),  List.of("slow-api"), 0, Duration.ofSeconds(1)),
                new Job("quick",    sleep(200),  List.of(),           0, Duration.ofSeconds(1))
        );
        start = System.nanoTime();
        Map<String, JobStatus> timeoutResults = new ConcurrentRunner(1).run(timeoutJobs);
        System.out.printf("Took %d ms: %s%n", (System.nanoTime() - start) / 1_000_000, timeoutResults);

        System.out.println();
        System.out.println("--- Retries (" + threads + " threads) ---");
        List<Job> retryJobs = List.of(
                new Job("fetch-data",  flaky(2),               List.of(),             3, TIMEOUT),
                new Job("train-model", sleep(100),             List.of("fetch-data"), 0, TIMEOUT),
                new Job("upload",      fail("S3 unavailable"), List.of(),             2, TIMEOUT),
                new Job("notify",      sleep(100),             List.of("upload"),     0, TIMEOUT),
                new Job("warm-cache",  hangsOnce(),            List.of(),             1, Duration.ofMillis(500))
        );
        start = System.nanoTime();
        Map<String, JobStatus> retryResults = new ConcurrentRunner(threads).run(retryJobs);
        System.out.printf("Took %d ms: %s%n", (System.nanoTime() - start) / 1_000_000, retryResults);

        System.out.println();
        System.out.println("--- Cycle detection ---");
        List<Job> cyclic = List.of(
                new Job("a", sleep(10), List.of("b"), 0, TIMEOUT),
                new Job("b", sleep(10), List.of("a"), 0, TIMEOUT),
                new Job("c", sleep(10), List.of("a"), 0, TIMEOUT)
        );
        try {
            new ConcurrentRunner(threads).run(cyclic);
        } catch (IllegalStateException e) {
            System.out.println("Rejected: " + e.getMessage());
        }
    }

    private static Callable<Void> sleep(long millis) {
        return () -> {
            Thread.sleep(millis);
            return null;
        };
    }

    private static Callable<Void> fail(String message) {
        return () -> {
            throw new RuntimeException(message);
        };
    }

    /** Throws on the first {@code failures} calls, then succeeds. */
    private static Callable<Void> flaky(int failures) {
        AtomicInteger calls = new AtomicInteger();
        return () -> {
            int call = calls.incrementAndGet();
            if (call <= failures) {
                throw new RuntimeException("transient failure #" + call);
            }
            return null;
        };
    }

    /** Hangs on the first call (so it times out), then finishes quickly. */
    private static Callable<Void> hangsOnce() {
        AtomicInteger calls = new AtomicInteger();
        return () -> {
            Thread.sleep(calls.incrementAndGet() == 1 ? 10_000 : 100);
            return null;
        };
    }
}
