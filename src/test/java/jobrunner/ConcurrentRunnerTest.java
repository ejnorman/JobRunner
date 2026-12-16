package jobrunner;

import static jobrunner.TestJobs.blockForever;
import static jobrunner.TestJobs.fail;
import static jobrunner.TestJobs.flaky;
import static jobrunner.TestJobs.job;
import static jobrunner.TestJobs.noop;
import static jobrunner.TestJobs.sleep;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ConcurrentRunnerTest {

    private static Map<String, JobResult> run(int threads, List<Job> jobs) {
        // A concurrency bug often shows up as a hang; fail the test instead of freezing the build.
        return assertTimeoutPreemptively(Duration.ofSeconds(30), () -> new ConcurrentRunner(threads).run(jobs));
    }

    // --- Parallelism and ordering ---

    @Test
    void runsIndependentJobsAtTheSameTime() {
        // Each job waits for the other to start, so this can only succeed if both run at once.
        CountDownLatch bothStarted = new CountDownLatch(2);
        Callable<Void> rendezvous = () -> {
            bothStarted.countDown();
            if (!bothStarted.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the other job never started");
            }
            return null;
        };

        Map<String, JobResult> results = run(2, List.of(job("a", rendezvous), job("b", rendezvous)));

        assertEquals(JobStatus.SUCCEEDED, results.get("a").status());
        assertEquals(JobStatus.SUCCEEDED, results.get("b").status());
    }

    @Test
    void startsJobOnlyAfterAllItsDependenciesFinish() {
        Queue<String> events = new ConcurrentLinkedQueue<>();
        List<Job> jobs = List.of(
                job("build", recording(events, "build", 50)),
                job("test", recording(events, "test", 30), "build"),
                job("lint", recording(events, "lint", 10), "build"),
                job("deploy", recording(events, "deploy", 0), "test", "lint"));

        Map<String, JobResult> results = run(4, jobs);

        List<String> order = new ArrayList<>(events);
        assertTrue(order.indexOf("end build") < order.indexOf("start test"), order.toString());
        assertTrue(order.indexOf("end build") < order.indexOf("start lint"), order.toString());
        assertTrue(order.indexOf("end test") < order.indexOf("start deploy"), order.toString());
        assertTrue(order.indexOf("end lint") < order.indexOf("start deploy"), order.toString());
        assertTrue(results.values().stream().allMatch(r -> r.status() == JobStatus.SUCCEEDED));
    }

    @Test
    void returnsResultsInInputOrder() {
        Map<String, JobResult> results = run(4, List.of(
                job("slow", sleep(100)), job("fast", noop()), job("after", noop(), "fast")));

        assertEquals(List.of("slow", "fast", "after"), List.copyOf(results.keySet()));
    }

    @Test
    void doesNotDeadlockWithOneThreadAndALongChain() {
        // If jobs blocked while waiting on their dependencies, one thread would deadlock here.
        List<Job> chain = new ArrayList<>();
        chain.add(job("j0", noop()));
        for (int i = 1; i < 100; i++) {
            chain.add(job("j" + i, noop(), "j" + (i - 1)));
        }

        Map<String, JobResult> results = run(1, chain);

        assertTrue(results.values().stream().allMatch(r -> r.status() == JobStatus.SUCCEEDED));
    }

    // --- Failures and skipping ---

    @Test
    void skipsEverythingDownstreamOfAFailureButNotOtherJobs() {
        AtomicBoolean downstreamRan = new AtomicBoolean();
        Callable<Void> markRan = () -> {
            downstreamRan.set(true);
            return null;
        };

        Map<String, JobResult> results = run(4, List.of(
                job("a", fail("boom")),
                job("b", markRan, "a"),
                job("c", markRan, "b"),
                job("independent", noop())));

        assertEquals(new JobResult("a", JobStatus.FAILED, 1, results.get("a").durationMs(), "boom"), results.get("a"));
        assertEquals(JobResult.skipped("b", "dependency 'a' FAILED"), results.get("b"));
        assertEquals(JobResult.skipped("c", "dependency 'b' SKIPPED"), results.get("c"));
        assertEquals(JobStatus.SUCCEEDED, results.get("independent").status());
        assertFalse(downstreamRan.get(), "a skipped job must never run");
    }

    @Test
    void rejectsCycleBeforeRunningAnything() {
        AtomicBoolean ran = new AtomicBoolean();
        Callable<Void> markRan = () -> {
            ran.set(true);
            return null;
        };
        List<Job> jobs = List.of(job("free", markRan), job("a", markRan, "b"), job("b", markRan, "a"));

        assertThrows(IllegalStateException.class, () -> new ConcurrentRunner(2).run(jobs));
        assertFalse(ran.get());
    }

    // --- Retries ---

    @Test
    void retriesUntilTheJobSucceeds() {
        AtomicInteger calls = new AtomicInteger();

        JobResult result = run(2, List.of(job("flaky", flaky(2, calls), 3, TestJobs.LONG_TIMEOUT))).get("flaky");

        assertEquals(JobStatus.SUCCEEDED, result.status());
        assertEquals(3, result.attempts());
        assertEquals(3, calls.get());
    }

    @Test
    void givesUpAfterMaxRetries() {
        AtomicInteger calls = new AtomicInteger();

        JobResult result = run(2, List.of(job("broken", flaky(99, calls), 2, TestJobs.LONG_TIMEOUT))).get("broken");

        assertEquals(JobStatus.FAILED, result.status());
        assertEquals(3, result.attempts());
        assertEquals(3, calls.get());
        assertEquals("transient failure #3", result.detail());
    }

    @Test
    void dependentsWaitForRetriesToFinish() {
        AtomicInteger calls = new AtomicInteger();

        Map<String, JobResult> results = run(2, List.of(
                job("flaky", flaky(1, calls), 1, TestJobs.LONG_TIMEOUT),
                job("after", noop(), "flaky")));

        assertEquals(JobStatus.SUCCEEDED, results.get("flaky").status());
        assertEquals(JobStatus.SUCCEEDED, results.get("after").status());
    }

    // --- Timeouts ---

    @Test
    void timesOutAndInterruptsALongRunningJob() {
        AtomicBoolean interrupted = new AtomicBoolean();
        Callable<Void> hang = () -> {
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                interrupted.set(true);
                throw e;
            }
            return null;
        };

        JobResult result = run(2, List.of(job("hang", hang, 0, Duration.ofMillis(200)))).get("hang");

        assertEquals(JobStatus.TIMED_OUT, result.status());
        assertEquals("exceeded timeout of 200 ms", result.detail());
        // run() waits for cancelled jobs to finish cleaning up, so this is already settled.
        assertTrue(interrupted.get(), "the timed-out job should have been interrupted");
    }

    @Test
    void retriesTimeoutsAndSumsTheTimeOfEveryAttempt() {
        JobResult result = run(2, List.of(job("hang", blockForever(), 1, Duration.ofMillis(100)))).get("hang");

        assertEquals(JobStatus.TIMED_OUT, result.status());
        assertEquals(2, result.attempts());
        assertEquals(200, result.durationMs());
    }

    @Test
    void timeoutClockStartsWhenTheJobStartsNotWhenItIsQueued() {
        // One thread: "queued" waits ~500 ms behind "first", longer than its own 300 ms timeout.
        Map<String, JobResult> results = run(1, List.of(
                job("first", sleep(500)),
                job("queued", sleep(10), 0, Duration.ofMillis(300))));

        assertEquals(JobStatus.SUCCEEDED, results.get("queued").status());
    }

    /** A task that records when it starts and ends. */
    private static Callable<Void> recording(Queue<String> events, String id, long sleepMs) {
        return () -> {
            events.add("start " + id);
            Thread.sleep(sleepMs);
            events.add("end " + id);
            return null;
        };
    }
}
