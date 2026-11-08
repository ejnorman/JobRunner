package jobrunner;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;

/**
 * An immutable description of one unit of work. Immutable so it can be
 * shared freely between threads without any locking.
 */
public class Job {
    private final String id;
    private final Callable<Void> task;
    private final List<String> dependsOn;
    private final int maxRetries;
    private final Duration timeout;

    public Job(String id, Callable<Void> task, List<String> dependsOn,
               int maxRetries, Duration timeout) {
        this.id = Objects.requireNonNull(id, "id");
        this.task = Objects.requireNonNull(task, "task");
        this.dependsOn = List.copyOf(dependsOn); // unmodifiable copy: caller can't change it later
        this.maxRetries = maxRetries;
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        if (maxRetries < 0) {
            throw new IllegalArgumentException("maxRetries must be >= 0, got " + maxRetries);
        }
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive, got " + timeout);
        }
    }

    public String getId() { return id; }
    public Callable<Void> getTask() { return task; }
    public List<String> getDependsOn() { return dependsOn; }
    public int getMaxRetries() { return maxRetries; }
    public Duration getTimeout() { return timeout; }
}
