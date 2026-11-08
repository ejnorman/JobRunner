package jobrunner;

import java.io.PrintStream;
import java.util.Collection;
import java.util.EnumMap;
import java.util.Map;
import java.util.StringJoiner;

/** Prints the end-of-run summary table. */
public final class Report {

    private Report() {}

    /**
     * Example:
     * <pre>
     * JOB       STATUS     ATTEMPTS     TIME  DETAIL
     * upload    FAILED            3   121 ms  command exited with code 1 (output: logs/upload.log)
     * notify    SKIPPED           0        -  dependency 'upload' FAILED
     *
     * 1 succeeded, 1 failed, 1 skipped in 2312 ms
     * </pre>
     */
    public static void print(PrintStream out, Collection<JobResult> results, long wallClockMs) {
        int idWidth = "JOB".length();
        for (JobResult result : results) {
            idWidth = Math.max(idWidth, result.jobId().length());
        }
        String row = "%-" + idWidth + "s  %-9s  %8s  %7s  %s%n";

        out.printf(row, "JOB", "STATUS", "ATTEMPTS", "TIME", "DETAIL");
        Map<JobStatus, Integer> counts = new EnumMap<>(JobStatus.class);
        for (JobResult result : results) {
            String time = result.status() == JobStatus.SKIPPED ? "-" : result.durationMs() + " ms";
            out.printf(row, result.jobId(), result.status(), result.attempts(), time, result.detail());
            counts.merge(result.status(), 1, Integer::sum);
        }

        StringJoiner totals = new StringJoiner(", ");
        counts.forEach((status, count) ->
                totals.add(count + " " + status.name().toLowerCase().replace('_', ' ')));
        out.println();
        out.printf("%s in %d ms%n", totals, wallClockMs);
    }
}
