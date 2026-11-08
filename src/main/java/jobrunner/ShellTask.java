package jobrunner;

import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.concurrent.Callable;

/** Runs a shell command; its output is appended to a per-job log file. */
public class ShellTask implements Callable<Void> {
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

    private final String command;
    private final Path logFile;

    public ShellTask(String command, Path logFile) {
        this.command = command;
        this.logFile = logFile;
    }

    @Override
    public Void call() throws IOException, InterruptedException {
        Files.createDirectories(logFile.toAbsolutePath().getParent());
        Files.writeString(logFile, "=== " + LocalDateTime.now() + "  $ " + command + System.lineSeparator(),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);

        ProcessBuilder builder = WINDOWS
                ? new ProcessBuilder("cmd", "/c", command)
                : new ProcessBuilder("sh", "-c", command);
        // Output goes straight to a file. If it went to a pipe instead, we would
        // have to keep reading it: a chatty process fills the pipe buffer and blocks.
        Process process = builder
                .redirectErrorStream(true)
                .redirectOutput(Redirect.appendTo(logFile.toFile()))
                .start();
        try {
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                throw new IllegalStateException(
                        "command exited with code " + exitCode + " (output: " + logFile + ")");
            }
            return null;
        } catch (InterruptedException e) {
            // Timed out or cancelled. Interrupting this thread does not stop the
            // OS process, so kill it, and anything it started, explicitly.
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            throw e;
        }
    }
}
