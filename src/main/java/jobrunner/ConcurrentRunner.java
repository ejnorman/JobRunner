package jobrunner;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
 * Timeouts are enforced by a timer thread that cancels (interrupts) a job
 * that runs too long. Java cancellation is cooperative: a task that ignores
 * interrupts is still reported TIMED_OUT on time, but keeps its worker thread
 * busy until it finishes on its own.
 *
 * A failed or timed-out attempt is retried, up to the job's maxRetries, after
 * an exponential backoff. The wait happens on the timer thread, not by
 * sleeping in a worker, so no pool thread is wasted while a job waits to retry.
 */
public class ConcurrentRunner {
    private static final long BASE_BACKOFF_MS = 100;
    private static final long MAX_BACKOFF_MS = 5_000;
    private static final long SHUTDOWN_GRACE_SECONDS = 5;

    private final int threads;

    public ConcurrentRunner(int threads) {
        if (threads < 1) {
            throw new IllegalArgumentException("threads must be >= 1, got " + threads);
        }
        this.threads = threads;
    }

    public Map<String, JobResult> run(List<Job> jobs) throws InterruptedException {
        DependencyGraph graph = new DependencyGraph(jobs);
        graph.topologicalOrder(); // fail fast on cycles, before any thread starts
        return new Execution(graph, jobs).run();
    }

    /** Delay before attempt number {@code nextAttempt}: 100 ms, 200 ms, 400 ms, ... capped at 5 s. */
    static long backoffMs(int nextAttempt) {
        int doublings = Math.min(nextAttempt - 2, 20); // the cap keeps the shift from overflowing
        return Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS << doublings);
    }

    private static ScheduledExecutorService createTimer() {
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "timer");
            thread.setDaemon(true);
            return thread;
        });
        // Most jobs finish in time and cancel their timeout; drop those right
        // away instead of keeping them queued until their deadline.
        timer.setRemoveOnCancelPolicy(true);
        return timer;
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
        // Fires timeouts and delayed retries.
        private final ScheduledExecutorService timer = createTimer();
        // Job id -> number of its dependencies that haven't finished yet.
        private final Map<String, AtomicInteger> remainingDeps = new ConcurrentHashMap<>();
        private final Map<String, JobResult> results = new ConcurrentHashMap<>();
        // Counted down once per job when it reaches its final status (after
        // any retries, or skipped); the caller waits for zero.
        private final CountDownLatch finished;

        Execution(DependencyGraph graph, List<Job> jobs) {
            this.graph = graph;
            this.jobs = jobs;
            for (Job job : jobs) {
                remainingDeps.put(job.getId(), new AtomicInteger(job.getDependsOn().size()));
            }
            this.finished = new CountDownLatch(jobs.size());
        }

        Map<String, JobResult> run() throws InterruptedException {
            try {
                for (Job job : jobs) {
                    if (job.getDependsOn().isEmpty()) {
                        pool.execute(() -> execute(job, 1, 0));
                    }
                }
                finished.await();
            } finally {
                // Normally every task is done by now; if we were interrupted
                // while waiting, this also interrupts the jobs still running.
                pool.shutdownNow();
                timer.shutdownNow();
                // shutdownNow() and cancel() only *request* cancellation. A job
                // that just timed out may still be cleaning up on its worker
                // (e.g. killing its OS process). Wait for that, so nothing
                // outlives the run if the caller exits right after we return.
                if (!pool.awaitTermination(SHUTDOWN_GRACE_SECONDS, TimeUnit.SECONDS)) {
                    System.err.println("Warning: some jobs ignored cancellation and are still running");
                }
            }

            // Report in input order rather than completion order.
            Map<String, JobResult> ordered = new LinkedHashMap<>();
            for (Job job : jobs) {
                ordered.put(job.getId(), results.get(job.getId()));
            }
            return ordered;
        }

        /**
         * Runs one attempt of a job on a worker thread. Attempts are numbered from 1;
         * {@code priorMs} is the time spent in earlier attempts. Carrying it as an
         * argument, rather than in a shared field, means attempts (which may run
         * on different threads) share no mutable state.
         */
        private void execute(Job job, int attempt, long priorMs) {
            // Wrapping the task in a FutureTask gives it a state machine with a
            // single winner: it either completes or is cancelled, never both.
            FutureTask<Void> task = new FutureTask<>(job.getTask());
            long start = System.nanoTime();
            // The clock starts when the job starts running, not when it was
            // queued, so a job waiting for a free thread can't time out.
            ScheduledFuture<?> timeout = timer.schedule(
                    () -> onTimeout(job, attempt, priorMs, task), job.getTimeout().toMillis(), TimeUnit.MILLISECONDS);

            task.run(); // runs the job's task right here, on this thread
            timeout.cancel(false);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;

            switch (task.state()) {
                case SUCCESS -> {
                    JobLog.log(job.getId(), JobStatus.SUCCEEDED, elapsedMs, attemptLabel(job, attempt));
                    complete(new JobResult(job.getId(), JobStatus.SUCCEEDED, attempt, priorMs + elapsedMs, ""));
                }
                case FAILED -> onAttemptFailed(job, attempt, JobStatus.FAILED, elapsedMs, priorMs + elapsedMs,
                        describe(task.exceptionNow()));
                case CANCELLED -> {
                    // The timer won and has already handled this attempt.
                    // Clear its interrupt so it can't leak into this thread's next job.
                    Thread.interrupted();
                }
                default -> throw new IllegalStateException("task still running after run()");
            }
        }

        /** Runs on the timer thread when an attempt's timeout expires. */
        private void onTimeout(Job job, int attempt, long priorMs, FutureTask<Void> task) {
            // cancel() succeeds only if the task hasn't completed yet, so an
            // attempt that finishes at this exact moment is still handled once.
            if (task.cancel(true)) { // true = interrupt the worker running it
                long timeoutMs = job.getTimeout().toMillis();
                onAttemptFailed(job, attempt, JobStatus.TIMED_OUT, timeoutMs, priorMs + timeoutMs,
                        "exceeded timeout of " + timeoutMs + " ms");
            }
        }

        /** Retries the job if it has retries left; otherwise records the failure as final. */
        private void onAttemptFailed(Job job, int attempt, JobStatus status, long attemptMs, long totalMs,
                                     String reason) {
            if (attempt <= job.getMaxRetries()) {
                int nextAttempt = attempt + 1;
                long delayMs = backoffMs(nextAttempt);
                JobLog.log(job.getId(), "RETRYING", attemptMs, attemptLabel(job, attempt)
                        + status + ", next attempt in " + delayMs + " ms: " + reason);
                // The job is not complete, so dependents stay blocked and the
                // latch is not counted down until a later attempt settles it.
                timer.schedule(() -> pool.execute(() -> execute(job, nextAttempt, totalMs)),
                        delayMs, TimeUnit.MILLISECONDS);
            } else {
                JobLog.log(job.getId(), status, attemptMs, attemptLabel(job, attempt) + reason);
                complete(new JobResult(job.getId(), status, attempt, totalMs, reason));
            }
        }

        private static String attemptLabel(Job job, int attempt) {
            return job.getMaxRetries() == 0 ? "" : "[attempt " + attempt + "/" + (job.getMaxRetries() + 1) + "] ";
        }

        /** The exception's message, or its type when it has none (e.g. a bare NullPointerException). */
        private static String describe(Throwable error) {
            return error.getMessage() != null ? error.getMessage() : error.getClass().getName();
        }

        private void complete(JobResult result) {
            // Publish the result BEFORE releasing dependents: the thread that
            // drops a dependent's count to zero reads this status to decide
            // whether the dependent runs or is skipped.
            String jobId = result.jobId();
            results.put(jobId, result);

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
            Optional<JobResult> failedDep = job.getDependsOn().stream()
                    .map(results::get)
                    .filter(dep -> dep.status() != JobStatus.SUCCEEDED)
                    .findFirst();
            if (failedDep.isEmpty()) {
                pool.execute(() -> execute(job, 1, 0));
            } else {
                String reason = "dependency '" + failedDep.get().jobId() + "' " + failedDep.get().status();
                JobLog.log(job.getId(), JobStatus.SKIPPED, 0, reason);
                complete(JobResult.skipped(job.getId(), reason)); // cascades to its dependents
            }
        }
    }
}
