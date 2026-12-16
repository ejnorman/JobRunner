package jobrunner;

public enum JobStatus {
    SUCCEEDED,
    FAILED,
    TIMED_OUT,
    SKIPPED // never ran because a dependency did not succeed
}
