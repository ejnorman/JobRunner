package jobrunner;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

/**
 * Reads a JSON config file into a list of {@link Job}s. Example:
 * <pre>
 * {
 *   "threads": 4,
 *   "jobs": [
 *     { "id": "build", "shell": "echo building" },
 *     { "id": "test",  "sleepMs": 800, "dependsOn": ["build"], "retries": 1, "timeoutMs": 5000 }
 *   ]
 * }
 * </pre>
 * Each job does exactly one thing: run a {@code shell} command, or {@code sleepMs}
 * (handy for demos). Dependency problems (unknown ids, cycles) are reported by
 * {@link DependencyGraph} when the jobs are run.
 */
public final class ConfigLoader {
    private static final int DEFAULT_THREADS = 4;
    private static final long DEFAULT_TIMEOUT_MS = 60_000;
    private static final String DEFAULT_LOG_DIR = "logs";
    // Ids double as log file names, so keep them to safe characters.
    private static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9._-]+");

    // A typo such as "depends_on" is an error rather than silently ignored.
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private ConfigLoader() {}

    /** The loaded result. */
    public record Config(int threads, List<Job> jobs) {}

    // The JSON shape, as Jackson maps it. Boxed types are null when a field is absent.
    record FileSpec(Integer threads, String logDir, List<JobSpec> jobs) {}

    record JobSpec(String id, String shell, Long sleepMs, List<String> dependsOn,
                   Integer retries, Long timeoutMs) {}

    /**
     * @throws IOException if the file can't be read
     * @throws IllegalArgumentException if the file isn't valid JSON or isn't a valid config
     */
    public static Config load(Path path) throws IOException {
        FileSpec spec;
        try {
            spec = MAPPER.readValue(path.toFile(), FileSpec.class);
        } catch (UnrecognizedPropertyException e) {
            throw new IllegalArgumentException(String.format("%s line %d: unknown field \"%s\" (valid fields: %s)",
                    path, e.getLocation().getLineNr(), e.getPropertyName(), e.getKnownPropertyIds()));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(String.format("%s line %d, column %d: %s",
                    path, e.getLocation().getLineNr(), e.getLocation().getColumnNr(), e.getOriginalMessage()));
        }

        if (spec == null || spec.jobs() == null || spec.jobs().isEmpty()) {
            throw new IllegalArgumentException(path + ": \"jobs\" must be a non-empty list");
        }
        int threads = spec.threads() != null ? spec.threads() : DEFAULT_THREADS;
        if (threads < 1) {
            throw new IllegalArgumentException(path + ": \"threads\" must be >= 1, got " + threads);
        }
        Path logDir = Path.of(spec.logDir() != null ? spec.logDir() : DEFAULT_LOG_DIR);

        List<Job> jobs = new ArrayList<>();
        for (int i = 0; i < spec.jobs().size(); i++) {
            JobSpec job = spec.jobs().get(i);
            String where = path + ": job " + (job != null && job.id() != null ? "'" + job.id() + "'" : "#" + (i + 1));
            try {
                jobs.add(toJob(job, logDir));
            } catch (IllegalArgumentException | NullPointerException e) {
                throw new IllegalArgumentException(where + ": " + e.getMessage());
            }
        }
        return new Config(threads, jobs);
    }

    private static Job toJob(JobSpec spec, Path logDir) {
        if (spec == null) {
            throw new IllegalArgumentException("must be an object, got null");
        }
        if (spec.id() == null || !VALID_ID.matcher(spec.id()).matches()) {
            throw new IllegalArgumentException("\"id\" is required and may contain only letters, digits, '.', '_' and '-'");
        }
        if ((spec.shell() == null) == (spec.sleepMs() == null)) {
            throw new IllegalArgumentException("set exactly one of \"shell\" or \"sleepMs\"");
        }
        if (spec.sleepMs() != null && spec.sleepMs() < 0) {
            throw new IllegalArgumentException("\"sleepMs\" must be >= 0");
        }
        int retries = spec.retries() != null ? spec.retries() : 0;
        if (retries < 0) {
            throw new IllegalArgumentException("\"retries\" must be >= 0, got " + retries);
        }
        long timeoutMs = spec.timeoutMs() != null ? spec.timeoutMs() : DEFAULT_TIMEOUT_MS;
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException("\"timeoutMs\" must be > 0, got " + timeoutMs);
        }

        Callable<Void> task = spec.shell() != null
                ? new ShellTask(spec.shell(), logDir.resolve(spec.id() + ".log"))
                : sleep(spec.sleepMs());
        return new Job(spec.id(), task,
                spec.dependsOn() != null ? spec.dependsOn() : List.of(),
                retries, Duration.ofMillis(timeoutMs));
    }

    private static Callable<Void> sleep(long millis) {
        return () -> {
            Thread.sleep(millis);
            return null;
        };
    }
}
