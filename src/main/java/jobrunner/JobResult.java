package jobrunner;

/**
 * The final outcome of one job.
 *
 * @param attempts   how many times the job was started (0 if it was skipped)
 * @param durationMs time spent running, summed over all attempts (backoff waits excluded)
 * @param detail     why the job did not succeed; empty when it did
 */
public record JobResult(String jobId, JobStatus status, int attempts, long durationMs, String detail) {

    static JobResult skipped(String jobId, String reason) {
        return new JobResult(jobId, JobStatus.SKIPPED, 0, 0, reason);
    }
}
