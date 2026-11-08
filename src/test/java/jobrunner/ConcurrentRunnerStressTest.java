package jobrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Randomized tests that hunt for race conditions: many random dependency graphs,
 * run with more threads than cores and with tiny jobs to maximize contention.
 * Seeds are fixed, so a failure reproduces exactly.
 */
class ConcurrentRunnerStressTest {

    /** Without timeouts or retries, the result must be exactly what a one-at-a-time run gives. */
    @Test
    void matchesSequentialRunnerOnRandomGraphs() {
        Random random = new Random(42);
        for (int iteration = 0; iteration < 50; iteration++) {
            Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
            List<Job> jobs = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                String id = "j" + i;
                AtomicInteger count = new AtomicInteger();
                calls.put(id, count);
                boolean fails = random.nextInt(40) == 0;
                jobs.add(new Job(id, () -> {
                    count.incrementAndGet();
                    if (fails) {
                        throw new IllegalStateException("boom");
                    }
                    return null;
                }, randomDeps(random, i), 0, TestJobs.LONG_TIMEOUT));
            }

            Map<String, JobStatus> expected = new SequentialRunner().run(jobs);
            calls.values().forEach(count -> count.set(0));
            Map<String, JobResult> actual = runWithHangGuard(jobs);

            Map<String, JobStatus> actualStatuses = new LinkedHashMap<>();
            actual.forEach((id, result) -> actualStatuses.put(id, result.status()));
            assertEquals(expected, actualStatuses, "iteration " + iteration);
            for (Job job : jobs) {
                int expectedCalls = expected.get(job.getId()) == JobStatus.SKIPPED ? 0 : 1;
                assertEquals(expectedCalls, calls.get(job.getId()).get(),
                        "iteration " + iteration + ": calls to " + job.getId());
            }
        }
    }

    /**
     * Job durations straddle the timeout, so "finished" and "timed out" race
     * constantly, and failed attempts are retried. Whatever happens, every
     * job must settle exactly once and the invariants below must hold.
     */
    @Test
    void timeoutsAndRetriesKeepEveryInvariant() {
        Random random = new Random(7);
        for (int iteration = 0; iteration < 15; iteration++) {
            Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
            Set<String> bodiesFinished = ConcurrentHashMap.newKeySet();
            Set<String> startedEarly = ConcurrentHashMap.newKeySet();
            List<Job> jobs = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                String id = "j" + i;
                List<String> deps = randomDeps(random, i);
                AtomicInteger count = new AtomicInteger();
                calls.put(id, count);
                long seed = random.nextLong();
                jobs.add(new Job(id, () -> {
                    int call = count.incrementAndGet();
                    if (!bodiesFinished.containsAll(deps)) {
                        startedEarly.add(id); // started before a dependency finished: a scheduling bug
                    }
                    Random r = new Random(seed + call);
                    TimeUnit.MICROSECONDS.sleep(r.nextInt(6000)); // 0-6 ms against a 3 ms timeout
                    if (r.nextInt(10) < 3) {
                        throw new IllegalStateException("boom");
                    }
                    bodiesFinished.add(id);
                    return null;
                }, deps, random.nextInt(3), Duration.ofMillis(3)));
            }

            Map<String, JobResult> results = runWithHangGuard(jobs);

            String where = "iteration " + iteration + ": ";
            assertTrue(startedEarly.isEmpty(), where + "jobs started before their dependencies finished: " + startedEarly);
            for (Job job : jobs) {
                JobResult result = results.get(job.getId());
                assertNotNull(result, where + "no result for " + job.getId());
                boolean depsSucceeded = job.getDependsOn().stream()
                        .allMatch(dep -> results.get(dep).status() == JobStatus.SUCCEEDED);

                if (result.status() == JobStatus.SKIPPED) {
                    assertTrue(!depsSucceeded, where + job.getId() + " skipped although its dependencies succeeded");
                    assertEquals(0, calls.get(job.getId()).get(), where + "skipped job " + job.getId() + " ran");
                } else {
                    assertTrue(depsSucceeded, where + job.getId() + " ran although a dependency did not succeed");
                    int maxAttempts = job.getMaxRetries() + 1;
                    assertTrue(result.attempts() >= 1 && result.attempts() <= maxAttempts,
                            where + job.getId() + " made " + result.attempts() + " attempts, max " + maxAttempts);
                    // A timed-out attempt may be cancelled before its body starts, hence <=.
                    assertTrue(calls.get(job.getId()).get() <= result.attempts(), where + job.getId());
                    if (result.status() != JobStatus.SUCCEEDED) {
                        assertEquals(maxAttempts, result.attempts(), where + job.getId() + " gave up early");
                    }
                }
            }
        }
    }

    private static Map<String, JobResult> runWithHangGuard(List<Job> jobs) {
        return assertTimeoutPreemptively(Duration.ofSeconds(60), () -> new ConcurrentRunner(8).run(jobs));
    }

    /** Up to two dependencies on earlier jobs, so the graph never has a cycle. */
    private static List<String> randomDeps(Random random, int index) {
        List<String> deps = new ArrayList<>();
        for (int k = 0; index > 0 && k < random.nextInt(3); k++) {
            String dep = "j" + random.nextInt(index);
            if (!deps.contains(dep)) {
                deps.add(dep);
            }
        }
        return deps;
    }
}
