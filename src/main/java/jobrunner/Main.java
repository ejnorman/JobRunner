package jobrunner;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

/**
 * Command-line entry point. Kept thin: parse arguments, load the config,
 * run the jobs, print a summary.
 *
 * Exit codes: 0 = every job succeeded, 1 = some job did not, 2 = bad usage or config.
 */
public class Main {
    private static final String USAGE = "Usage: java -jar jobrunner.jar <config.json> [--threads N]";

    public static void main(String[] args) throws InterruptedException {
        System.exit(run(args));
    }

    static int run(String[] args) throws InterruptedException {
        Path configPath = null;
        Integer threadsOverride = null;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--threads") && i + 1 < args.length) {
                try {
                    threadsOverride = Integer.parseInt(args[++i]);
                } catch (NumberFormatException e) {
                    return usageError("--threads needs a number, got '" + args[i] + "'");
                }
            } else if (args[i].startsWith("--") || configPath != null) {
                return usageError("unexpected argument '" + args[i] + "'");
            } else {
                configPath = Path.of(args[i]);
            }
        }
        if (configPath == null) {
            return usageError("missing config file");
        }

        Map<String, JobStatus> results;
        long start = System.nanoTime();
        try {
            ConfigLoader.Config config = ConfigLoader.load(configPath);
            int threads = threadsOverride != null ? threadsOverride : config.threads();
            System.out.printf("Running %d jobs from %s on %d threads%n",
                    config.jobs().size(), configPath, threads);
            results = new ConcurrentRunner(threads).run(config.jobs());
        } catch (IOException e) {
            System.err.println("Cannot read config file: " + e);
            return 2;
        } catch (IllegalArgumentException | IllegalStateException e) {
            // Bad JSON, invalid fields, unknown dependency, cycle, bad thread count.
            System.err.println("Invalid configuration: " + e.getMessage());
            return 2;
        }
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        System.out.println();
        System.out.printf("Finished in %d ms: %s%n", elapsedMs, results);
        boolean allSucceeded = results.values().stream().allMatch(s -> s == JobStatus.SUCCEEDED);
        return allSucceeded ? 0 : 1;
    }

    private static int usageError(String message) {
        System.err.println("Error: " + message);
        System.err.println(USAGE);
        return 2;
    }
}
