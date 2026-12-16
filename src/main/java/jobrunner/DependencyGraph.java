package jobrunner;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The jobs and the edges between them. Validates the input up front
 * (duplicate ids, unknown dependencies) and computes an execution order.
 */
public class DependencyGraph {
    private final Map<String, Job> jobsById = new LinkedHashMap<>();
    // Reverse edges: job id -> ids of the jobs that depend on it.
    private final Map<String, List<String>> dependents = new HashMap<>();

    public DependencyGraph(List<Job> jobs) {
        for (Job job : jobs) {
            if (jobsById.putIfAbsent(job.getId(), job) != null) {
                throw new IllegalArgumentException("Duplicate job id: " + job.getId());
            }
            dependents.put(job.getId(), new ArrayList<>());
        }
        for (Job job : jobs) {
            for (String dep : job.getDependsOn()) {
                if (!jobsById.containsKey(dep)) {
                    throw new IllegalArgumentException(
                            "Job '" + job.getId() + "' depends on unknown job '" + dep + "'");
                }
                dependents.get(dep).add(job.getId());
            }
        }
    }

    public Job getJob(String id) { return jobsById.get(id); }

    public List<String> getDependents(String id) { return List.copyOf(dependents.get(id)); }

    /**
     * Kahn's algorithm: repeatedly take a job with no unfinished dependencies,
     * then "finish" it by decrementing the count of every job that depends on it.
     * If jobs are left over at the end, they can never become ready: there is a cycle.
     */
    public List<Job> topologicalOrder() {
        Map<String, Integer> remainingDeps = new HashMap<>();
        Deque<String> ready = new ArrayDeque<>();
        for (Job job : jobsById.values()) {
            remainingDeps.put(job.getId(), job.getDependsOn().size());
            if (job.getDependsOn().isEmpty()) {
                ready.add(job.getId());
            }
        }

        List<Job> order = new ArrayList<>();
        while (!ready.isEmpty()) {
            String id = ready.poll();
            order.add(jobsById.get(id));
            for (String dependent : dependents.get(id)) {
                if (remainingDeps.merge(dependent, -1, Integer::sum) == 0) {
                    ready.add(dependent);
                }
            }
        }

        if (order.size() < jobsById.size()) {
            List<String> stuck = jobsById.keySet().stream()
                    .filter(id -> remainingDeps.get(id) > 0)
                    .toList();
            throw new IllegalStateException(
                    "Circular dependency detected; these jobs can never run: " + stuck);
        }
        return order;
    }
}
