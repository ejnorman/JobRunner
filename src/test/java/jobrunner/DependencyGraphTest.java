package jobrunner;

import static jobrunner.TestJobs.job;
import static jobrunner.TestJobs.noop;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class DependencyGraphTest {

    @Test
    void ordersEveryJobAfterItsDependencies() {
        List<Job> jobs = List.of(
                job("deploy", noop(), "test", "lint"),
                job("test", noop(), "build"),
                job("lint", noop(), "build"),
                job("build", noop()));

        List<String> order = new DependencyGraph(jobs).topologicalOrder().stream().map(Job::getId).toList();

        assertEquals(4, order.size());
        for (Job job : jobs) {
            for (String dep : job.getDependsOn()) {
                assertTrue(order.indexOf(dep) < order.indexOf(job.getId()),
                        dep + " should come before " + job.getId() + " in " + order);
            }
        }
    }

    @Test
    void rejectsCycleAndNamesTheStuckJobs() {
        List<Job> jobs = List.of(
                job("a", noop(), "b"),
                job("b", noop(), "a"),
                job("c", noop(), "a"),  // not in the cycle, but can never run
                job("d", noop()));

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new DependencyGraph(jobs).topologicalOrder());

        assertTrue(e.getMessage().contains("[a, b, c]"), e.getMessage());
    }

    @Test
    void rejectsJobThatDependsOnItself() {
        DependencyGraph graph = new DependencyGraph(List.of(job("a", noop(), "a")));

        assertThrows(IllegalStateException.class, graph::topologicalOrder);
    }

    @Test
    void rejectsUnknownDependency() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new DependencyGraph(List.of(job("a", noop(), "ghost"))));

        assertEquals("Job 'a' depends on unknown job 'ghost'", e.getMessage());
    }

    @Test
    void rejectsDuplicateId() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new DependencyGraph(List.of(job("a", noop()), job("a", noop()))));

        assertEquals("Duplicate job id: a", e.getMessage());
    }
}
