package jobrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ShellTaskTest {
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

    @TempDir
    Path dir;

    @Test
    void appendsCommandAndOutputToTheLogFile() throws Exception {
        Path log = dir.resolve("logs/job.log");

        new ShellTask("echo hello", log).call();
        new ShellTask("echo again", log).call();

        String content = Files.readString(log);
        assertTrue(content.contains("$ echo hello") && content.contains("hello"), content);
        assertTrue(content.contains("$ echo again") && content.contains("again"), content);
    }

    @Test
    void nonZeroExitCodeIsAFailure() {
        Path log = dir.resolve("job.log");

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new ShellTask("exit 3", log).call());

        assertEquals("command exited with code 3 (output: " + log + ")", e.getMessage());
    }

    @Test
    void interruptKillsTheWholeProcessTree() throws Exception {
        Path marker = dir.resolve("marker.txt");
        Path log = dir.resolve("job.log");
        // The shell starts a child process, which writes the marker after 2 s.
        // Killing only the shell would leave the child running to write it.
        String command = WINDOWS
                ? "powershell -NoProfile -Command Start-Sleep -Seconds 2; Set-Content -Path '" + marker + "' -Value done"
                : "sh -c 'sleep 2; echo done > \"" + marker + "\"'";

        // Control: left alone, the command does write the marker.
        new ShellTask(command, log).call();
        assertTrue(Files.exists(marker), "control run should create the marker");
        Files.delete(marker);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<Void> running = executor.submit(new ShellTask(command, log));
        Thread.sleep(1000);
        running.cancel(true); // interrupts the thread, as a timeout does
        executor.shutdown();
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "task should stop promptly");

        Thread.sleep(4000); // well past when the child would have written the marker
        assertFalse(Files.exists(marker), "a process from the cancelled task outlived it");
    }
}
