package jobrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exit codes are the CLI's contract with scripts and CI, so pin them down. */
class MainTest {

    @TempDir
    Path dir;

    @Test
    void exitsZeroWhenEveryJobSucceeds() throws Exception {
        assertEquals(0, Main.run(new String[] {config("{ \"id\": \"a\", \"sleepMs\": 1 }")}));
    }

    @Test
    void exitsOneWhenAnyJobDoesNotSucceed() throws Exception {
        String jobs = "{ \"id\": \"a\", \"sleepMs\": 1 }, { \"id\": \"b\", \"sleepMs\": 500, \"timeoutMs\": 50 }";

        assertEquals(1, Main.run(new String[] {config(jobs)}));
    }

    @Test
    void exitsTwoForBadUsageOrConfig() throws Exception {
        assertEquals(2, Main.run(new String[] {}));
        assertEquals(2, Main.run(new String[] {dir.resolve("missing.json").toString()}));
        assertEquals(2, Main.run(new String[] {config("{ \"id\": \"a\", \"sleepMs\": 1 }"), "--threads", "x"}));
        assertEquals(2, Main.run(new String[] {config("{ \"id\": \"a\", \"sleepMs\": 1, \"dependsOn\": [\"a\"] }")}));
    }

    @Test
    void threadsFlagOverridesTheConfig() throws Exception {
        // The config's thread count is invalid, so this only passes if the flag wins.
        Path file = dir.resolve("jobs.json");
        Files.writeString(file, "{ \"threads\": 1, \"jobs\": [ { \"id\": \"a\", \"sleepMs\": 1 } ] }");

        assertEquals(2, Main.run(new String[] {file.toString(), "--threads", "0"}));
        assertEquals(0, Main.run(new String[] {file.toString(), "--threads", "8"}));
    }

    private String config(String jobs) throws Exception {
        Path file = dir.resolve("jobs.json");
        Files.writeString(file, "{ \"jobs\": [ " + jobs + " ] }");
        return file.toString();
    }
}
