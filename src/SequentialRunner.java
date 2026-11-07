import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs jobs one at a time in dependency order. No threads yet: this is the
 * correctness baseline the concurrent runner will be checked against.
 * Timeouts and retries are ignored for now.
 */
public class SequentialRunner {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    public Map<String, JobStatus> run(List<Job> jobs) {
        DependencyGraph graph = new DependencyGraph(jobs);
        Map<String, JobStatus> results = new LinkedHashMap<>();

        for (Job job : graph.topologicalOrder()) {
            boolean depsSucceeded = job.getDependsOn().stream()
                    .allMatch(dep -> results.get(dep) == JobStatus.SUCCEEDED);
            if (!depsSucceeded) {
                results.put(job.getId(), JobStatus.SKIPPED);
                log(job.getId(), JobStatus.SKIPPED, 0, "a dependency did not succeed");
                continue;
            }

            long start = System.nanoTime();
            JobStatus status;
            String detail = "";
            try {
                job.getTask().call();
                status = JobStatus.SUCCEEDED;
            } catch (Exception e) {
                status = JobStatus.FAILED;
                detail = e.toString();
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            results.put(job.getId(), status);
            log(job.getId(), status, elapsedMs, detail);
        }
        return results;
    }

    private static void log(String jobId, JobStatus status, long elapsedMs, String detail) {
        System.out.printf("[%s] %-14s %-9s %5d ms  %s%n",
                LocalTime.now().format(TIME), jobId, status, elapsedMs, detail);
    }
}
