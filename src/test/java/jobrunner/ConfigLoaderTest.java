package jobrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigLoaderTest {

    @TempDir
    Path dir;

    @Test
    void loadsJobsAndAppliesDefaults() throws IOException {
        ConfigLoader.Config config = ConfigLoader.load(write("""
                {
                  "threads": 3,
                  "jobs": [
                    { "id": "build", "shell": "echo hi" },
                    { "id": "test", "sleepMs": 10, "dependsOn": ["build"], "retries": 2, "timeoutMs": 5000 }
                  ]
                }
                """));

        assertEquals(3, config.threads());
        Job build = config.jobs().get(0);
        assertEquals("build", build.getId());
        assertInstanceOf(ShellTask.class, build.getTask());
        assertEquals(List.of(), build.getDependsOn());
        assertEquals(0, build.getMaxRetries());
        assertEquals(Duration.ofSeconds(60), build.getTimeout());

        Job test = config.jobs().get(1);
        assertEquals(List.of("build"), test.getDependsOn());
        assertEquals(2, test.getMaxRetries());
        assertEquals(Duration.ofSeconds(5), test.getTimeout());
    }

    @Test
    void defaultsToFourThreads() throws IOException {
        assertEquals(4, ConfigLoader.load(write("{ \"jobs\": [ { \"id\": \"a\", \"sleepMs\": 1 } ] }")).threads());
    }

    @Test
    void reportsUnknownFieldWithTheValidOnes() {
        String message = loadError("{ \"jobs\": [ { \"id\": \"a\", \"shell\": \"echo\", \"depends_on\": [] } ] }");

        assertTrue(message.contains("unknown field \"depends_on\""), message);
        assertTrue(message.contains("dependsOn"), message);
    }

    @Test
    void reportsSyntaxErrorWithItsLine() {
        String message = loadError("{\n  \"jobs\": [\n    { \"id\": \"a\", }\n  ]\n}");

        assertTrue(message.contains("line 3"), message);
    }

    @Test
    void requiresExactlyOneAction() {
        assertTrue(loadError("{ \"jobs\": [ { \"id\": \"a\" } ] }").contains("exactly one of"));
        assertTrue(loadError("{ \"jobs\": [ { \"id\": \"a\", \"shell\": \"x\", \"sleepMs\": 1 } ] }")
                .contains("exactly one of"));
    }

    @Test
    void rejectsInvalidValuesAndNamesTheJob() {
        assertTrue(loadError("{ \"jobs\": [ { \"id\": \"../evil\", \"sleepMs\": 1 } ] }").contains("\"id\""));
        assertTrue(loadError("{ \"jobs\": [ { \"id\": \"a\", \"sleepMs\": 1, \"retries\": -1 } ] }")
                .contains("job 'a': \"retries\" must be >= 0"));
        assertTrue(loadError("{ \"jobs\": [ { \"id\": \"a\", \"sleepMs\": 1, \"timeoutMs\": 0 } ] }")
                .contains("\"timeoutMs\" must be > 0"));
        assertTrue(loadError("{ \"threads\": 0, \"jobs\": [ { \"id\": \"a\", \"sleepMs\": 1 } ] }")
                .contains("\"threads\" must be >= 1"));
    }

    @Test
    void rejectsMissingOrEmptyJobList() {
        assertTrue(loadError("{ \"jobs\": [] }").contains("non-empty"));
        assertTrue(loadError("{}").contains("non-empty"));
    }

    @Test
    void missingFileIsAnIoError() {
        assertThrows(IOException.class, () -> ConfigLoader.load(dir.resolve("missing.json")));
    }

    private Path write(String json) throws IOException {
        Path file = dir.resolve("jobs.json");
        Files.writeString(file, json);
        return file;
    }

    private String loadError(String json) {
        return assertThrows(IllegalArgumentException.class, () -> ConfigLoader.load(write(json))).getMessage();
    }
}
