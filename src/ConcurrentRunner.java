import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs jobs on a fixed thread pool, executing independent jobs in parallel.
 *
 * Scheduling is event-driven: a job is submitted only once its last dependency
 * has finished, so a worker thread never sits blocked waiting on another job.
 * (If tasks instead blocked on their dependencies inside the pool, a chain
 * longer than the pool size would occupy every thread with waiting tasks and
 * deadlock.)
 * Timeouts and retries are ignored for now.
 */
public class ConcurrentRunner {
    private final int threads;

    public ConcurrentRunner(int threads) {
        if (threads < 1) {
            throw new IllegalArgumentException("threads must be >= 1, got " + threads);
        }
        this.threads = threads;
    }

    public Map<String, JobStatus> run(List<Job> jobs) throws InterruptedException {
        DependencyGraph graph = new DependencyGraph(jobs);
        graph.topologicalOrder(); // fail fast on cycles, before any thread starts
        return new Execution(graph, jobs).run();
    }

    /**
     * The state of a single run. Its fields are read and written by many worker
     * threads at once, so each one is a thread-safe type.
     * (The graph is only read after construction, and handing work to the pool
     * guarantees workers see it fully built, so it needs no locking.)
     */
    private class Execution {
        private final DependencyGraph graph;
        private final List<Job> jobs;
        private final ExecutorService pool = Executors.newFixedThreadPool(threads);
        // Job id -> number of its dependencies that haven't finished yet.
        private final Map<String, AtomicInteger> remainingDeps = new ConcurrentHashMap<>();
        private final Map<String, JobStatus> results = new ConcurrentHashMap<>();
        // Counted down once per job (run or skipped); the caller waits for zero.
        private final CountDownLatch finished;

        Execution(DependencyGraph graph, List<Job> jobs) {
            this.graph = graph;
            this.jobs = jobs;
            for (Job job : jobs) {
                remainingDeps.put(job.getId(), new AtomicInteger(job.getDependsOn().size()));
            }
            this.finished = new CountDownLatch(jobs.size());
        }

        Map<String, JobStatus> run() throws InterruptedException {
            try {
                for (Job job : jobs) {
                    if (job.getDependsOn().isEmpty()) {
                        pool.execute(() -> execute(job));
                    }
                }
                finished.await();
            } finally {
                // Normally every task is done by now; if we were interrupted
                // while waiting, this also interrupts the jobs still running.
                pool.shutdownNow();
            }

            // Report in input order rather than completion order.
            Map<String, JobStatus> ordered = new LinkedHashMap<>();
            for (Job job : jobs) {
                ordered.put(job.getId(), results.get(job.getId()));
            }
            return ordered;
        }

        /** Runs on a worker thread. */
        private void execute(Job job) {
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
            JobLog.log(job.getId(), status, elapsedMs, detail);
            complete(job.getId(), status);
        }

        private void complete(String jobId, JobStatus status) {
            // Publish the result BEFORE releasing dependents: the thread that
            // drops a dependent's count to zero reads this status to decide
            // whether the dependent runs or is skipped.
            results.put(jobId, status);

            for (String dependentId : graph.getDependents(jobId)) {
                // decrementAndGet is atomic, so exactly one thread sees zero and
                // schedules the dependent. A plain int with "count--" here could
                // let two threads both see zero (job runs twice) or neither (it
                // never runs and the latch never reaches zero: a hang).
                if (remainingDeps.get(dependentId).decrementAndGet() == 0) {
                    onReady(graph.getJob(dependentId));
                }
            }
            finished.countDown();
        }

        /** Called exactly once per job, when its last dependency has finished. */
        private void onReady(Job job) {
            boolean depsSucceeded = job.getDependsOn().stream()
                    .allMatch(dep -> results.get(dep) == JobStatus.SUCCEEDED);
            if (depsSucceeded) {
                pool.execute(() -> execute(job));
            } else {
                JobLog.log(job.getId(), JobStatus.SKIPPED, 0, "a dependency did not succeed");
                complete(job.getId(), JobStatus.SKIPPED); // cascades to its dependents
            }
        }
    }
}
