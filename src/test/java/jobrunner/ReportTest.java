package jobrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReportTest {

    @Test
    void printsAlignedTableAndTotals() {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        Report.print(new PrintStream(buffer, true), List.of(
                new JobResult("build", JobStatus.SUCCEEDED, 1, 74, ""),
                new JobResult("upload-artifacts", JobStatus.FAILED, 3, 163, "exit code 1"),
                JobResult.skipped("notify", "dependency 'upload-artifacts' FAILED")), 2351);

        List<String> lines = buffer.toString().lines().map(String::stripTrailing).toList();
        assertEquals(List.of(
                "JOB               STATUS     ATTEMPTS     TIME  DETAIL",
                "build             SUCCEEDED         1    74 ms",
                "upload-artifacts  FAILED            3   163 ms  exit code 1",
                "notify            SKIPPED           0        -  dependency 'upload-artifacts' FAILED",
                "",
                "1 succeeded, 1 failed, 1 skipped in 2351 ms"), lines);
    }
}
