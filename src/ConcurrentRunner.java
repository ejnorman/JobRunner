import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs jobs on a fixed thread pool, executing independent jobs in parallel.
 *
 * Scheduling is event-driven: a job is submitted only once its last dependency
 * has finished, so a worker thread never sits blocked waiting on another job.
 * (If tasks instead blocked on their dependencies inside the pool, a chain
 * longer than the pool size would occupy every thread with waiting tasks and
 * deadlock.)
 *
 * Timeouts are enforced by a watchdog thread that cancels (interrupts) a job
 * that runs too long. Java cancellation is cooperative: a task that ignores
 * interrupts is still reported TIMED_OUT on time, but keeps its worker thread
 * busy until it finishes on its own.
 * Retries are not implemented yet.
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

    private static ScheduledExecutorService createWatchdog() {
        ScheduledThreadPoolExecutor watchdog = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "timeout-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        // Most jobs finish in time and cancel their timer; drop those right
        // away instead of keeping them queued until their deadline.
        watchdog.setRemoveOnCancelPolicy(true);
        return watchdog;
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
        private final ScheduledExecutorService watchdog = createWatchdog();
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
                watchdog.shutdownNow();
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
            // Wrapping the task in a FutureTask gives it a state machine with a
            // single winner: it either completes or is cancelled, never both.
            FutureTask<Void> attempt = new FutureTask<>(job.getTask());
            long start = System.nanoTime();
            // The clock starts when the job starts running, not when it was
            // queued, so a job waiting for a free thread can't time out.
            ScheduledFuture<?> timer = watchdog.schedule(
                    () -> onTimeout(job, attempt), job.getTimeout().toMillis(), TimeUnit.MILLISECONDS);

            attempt.run(); // runs the job's task right here, on this thread
            timer.cancel(false);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;

            JobStatus status;
            String detail = "";
            switch (attempt.state()) {
                case SUCCESS -> status = JobStatus.SUCCEEDED;
                case FAILED -> {
                    status = JobStatus.FAILED;
                    detail = attempt.exceptionNow().toString();
                }
                case CANCELLED -> {
                    // The watchdog won and has already reported TIMED_OUT.
                    // Clear its interrupt so it can't leak into this thread's next job.
                    Thread.interrupted();
                    return;
                }
                default -> throw new IllegalStateException("task still running after run()");
            }
            JobLog.log(job.getId(), status, elapsedMs, detail);
            complete(job.getId(), status);
        }

        /** Runs on the watchdog thread when a job's timeout expires. */
        private void onTimeout(Job job, FutureTask<Void> attempt) {
            // cancel() succeeds only if the task hasn't completed yet, so a job
            // that finishes at this exact moment is still reported only once.
            if (attempt.cancel(true)) { // true = interrupt the worker running it
                JobLog.log(job.getId(), JobStatus.TIMED_OUT, job.getTimeout().toMillis(),
                        "exceeded timeout of " + job.getTimeout().toMillis() + " ms");
                complete(job.getId(), JobStatus.TIMED_OUT);
            }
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
