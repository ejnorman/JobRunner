public enum JobStatus {
    SUCCEEDED,
    FAILED,
    SKIPPED // never ran because a dependency did not succeed
}
