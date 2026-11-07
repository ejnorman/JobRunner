import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

public class Main {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    public static void main(String[] args) {
        // Hardcoded for now; a config file replaces this in a later step.
        List<Job> jobs = List.of(
                new Job("build",        sleep(500),        List.of(),              0, TIMEOUT),
                new Job("test",         sleep(300),        List.of("build"),       1, TIMEOUT),
                new Job("lint",         sleep(200),        List.of("build"),       0, TIMEOUT),
                new Job("deploy",       sleep(100),        List.of("test", "lint"), 0, TIMEOUT),
                new Job("docs",         fail("docs generator crashed"), List.of(), 0, TIMEOUT),
                new Job("publish-docs", sleep(100),        List.of("docs"),        0, TIMEOUT)
        );

        Map<String, JobStatus> results = new SequentialRunner().run(jobs);
        System.out.println("Summary: " + results);

        System.out.println();
        System.out.println("--- Cycle detection ---");
        List<Job> cyclic = List.of(
                new Job("a", sleep(10), List.of("b"), 0, TIMEOUT),
                new Job("b", sleep(10), List.of("a"), 0, TIMEOUT),
                new Job("c", sleep(10), List.of("a"), 0, TIMEOUT)
        );
        try {
            new SequentialRunner().run(cyclic);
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
}
