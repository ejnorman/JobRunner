# JobRunner

A command-line job runner in Java. It reads a list of jobs from a JSON file and
runs them on a thread pool, respecting the dependencies between them. Independent jobs run
in parallel. Failed jobs can be retried with exponential backoff, and jobs that run too long are killed.
Think of it as a tiny cross between `make` and a CI pipeline runner.

```
$ java -jar target/jobrunner.jar examples/failures.json
Running 5 jobs from examples/failures.json on 4 threads
[21:41:44.206] pool-1-thread-1  healthy   SUCCEEDED    77 ms
[21:41:44.229] pool-1-thread-2  upload    RETRYING     94 ms  [attempt 1/3] FAILED, next attempt in 100 ms: command exited with code 1 (output: logs/upload.log)
...
JOB       STATUS     ATTEMPTS     TIME  DETAIL
healthy   SUCCEEDED         1    77 ms
upload    FAILED            3   163 ms  command exited with code 1 (output: logs/upload.log)
notify    SKIPPED           0        -  dependency 'upload' FAILED
slow-api  TIMED_OUT         2  2000 ms  exceeded timeout of 1000 ms
report    SKIPPED           0        -  dependency 'slow-api' TIMED_OUT

1 succeeded, 1 failed, 1 timed out, 2 skipped in 2351 ms
```

## Features

- **Dependencies**: a job starts only when every job it depends on has succeeded. If a dependency
  fails, everything downstream of it is skipped, and the summary says which dependency caused it.
- **Parallelism**: independent jobs run concurrently on a fixed-size thread pool.
- **Timeouts**: a job that runs too long is cancelled. For shell jobs, the process and
  any processes it started are killed.
- **Retries**: failed or timed-out jobs are retried with exponential backoff (100 ms, 200 ms, 400 ms, up to 5 s).
- **Validation up front**: cycles, unknown dependencies and invalid fields are reported before any job starts.
- **Usable from scripts and CI**: exit code `0` if every job succeeded, `1` if any did not, `2` for bad usage or config.

## Quick start

Requires JDK 21+ (`JAVA_HOME` must point to it). No Maven install is needed; the wrapper downloads it.

```bash
./mvnw package                                   # build target/jobrunner.jar (Windows: mvnw.cmd package)
java -jar target/jobrunner.jar examples/pipeline.json
java -jar target/jobrunner.jar examples/failures.json --threads 2
```

## Config format

```json
{
  "threads": 4,
  "jobs": [
    { "id": "build",  "shell": "echo compiling" },
    { "id": "test",   "sleepMs": 800, "dependsOn": ["build"], "retries": 1, "timeoutMs": 5000 },
    { "id": "deploy", "shell": "echo deploying", "dependsOn": ["test"] }
  ]
}
```

| Field       | Required | Default | Meaning |
|-------------|----------|---------|---------|
| `threads`   | no       | 4       | Thread pool size. `--threads N` on the command line overrides it. |
| `logDir`    | no       | `logs`  | Where shell jobs write their output (`<logDir>/<id>.log`). |
| `id`        | yes      |         | Unique name: letters, digits, `.`, `_`, `-`. |
| `shell`     | one of   |         | Command to run (`cmd /c` on Windows, `sh -c` elsewhere). A non-zero exit code is a failure. |
| `sleepMs`   | one of   |         | Wait this long instead (useful for demos and tests). |
| `dependsOn` | no       | `[]`    | Ids of jobs that must succeed first. |
| `retries`   | no       | 0       | Extra attempts after a failure or timeout. |
| `timeoutMs` | no       | 60000   | Per-attempt time limit. |

Unknown fields are rejected, so a typo like `depends_on` is an error, not silently ignored.

## How it works

The concurrency design is the interesting part. Each point below has a comment in the code explaining it.

- **Jobs start when they become ready, not by waiting.** Each job keeps an
  `AtomicInteger` count of its unfinished dependencies. When a job finishes, it decrements
  the counts of the jobs that depend on it, and whichever thread brings a count to zero submits that job.
  `decrementAndGet` is atomic, so each job is submitted exactly once. Worker threads never block
  while waiting on another job. If they did, a fixed-size pool could fill with waiting tasks and deadlock.
- **Each job is reported exactly once, even when a timeout and completion happen together.**
  Each attempt runs inside a `FutureTask`, which ends up either completed or cancelled, never both.
  The timeout handler acts only if `cancel()` succeeds, so a job that finishes at the same moment
  it times out is still recorded once.
- **The timeout clock starts when a job starts running**, not when it is queued, so a busy
  pool doesn't cause queued jobs to time out.
- **Cancellation is cooperative.** Interrupting a thread does not stop the OS process it started,
  so `ShellTask` catches the interrupt and kills the whole process tree. The runner then waits for
  cancelled jobs to finish this cleanup before returning. Without that wait, the JVM could exit
  and leave orphaned processes behind. This was a real bug found during development.
- **Waiting between retries doesn't occupy a pool thread.** Retries are scheduled on a
  `ScheduledExecutorService` instead of sleeping in a worker.
- **Shared state uses thread-safe types:** `ConcurrentHashMap` for results, `AtomicInteger`
  for dependency counts, and `CountDownLatch` to detect when all jobs are finished.
  `Job` is immutable. Attempt counts are passed between retries as method arguments, so they are never shared.

## Tests

```bash
./mvnw test
```

- **Unit tests** cover dependency ordering, skipping, retries, timeouts, config validation and exit codes.
  They use latches rather than timing wherever possible, so they don't fail at random.
- **Randomized stress tests** run many random dependency graphs on 8 threads and check invariants after each run.
  - Without timeouts, results must match a one-at-a-time `SequentialRunner`.
  - With timeouts and retries, no job may start before its dependencies finish, and every job must reach a final result exactly once.
  - Seeds are fixed, so a failure reproduces exactly.
- **A process-tree test** checks that a cancelled shell job leaves no child process running.

## Project layout

```
src/main/java/jobrunner/
  Main.java              command-line entry point
  ConfigLoader.java      JSON -> List<Job> (Jackson), with validation
  DependencyGraph.java   graph validation and topological sort (Kahn's algorithm)
  ConcurrentRunner.java  the scheduler: thread pool, timeouts, retries
  ShellTask.java         runs a command; kills its process tree on cancel
  Job.java, JobResult.java, JobStatus.java
  JobLog.java, Report.java   per-job log lines and the end-of-run summary
  SequentialRunner.java  one-at-a-time reference implementation, used by the tests
examples/                sample configs
```
