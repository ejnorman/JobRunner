package jobrunner;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/** Console logging shared by the runners. */
public final class JobLog {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private JobLog() {}

    public static void log(String jobId, JobStatus status, long elapsedMs, String detail) {
        log(jobId, status.name(), elapsedMs, detail);
    }

    /**
     * One printf call per line: PrintStream methods are synchronized, so lines
     * written by different threads never interleave mid-line.
     */
    public static void log(String jobId, String label, long elapsedMs, String detail) {
        System.out.printf("[%s] %-16s %-14s %-9s %5d ms  %s%n",
                LocalTime.now().format(TIME), Thread.currentThread().getName(),
                jobId, label, elapsedMs, detail);
    }
}
