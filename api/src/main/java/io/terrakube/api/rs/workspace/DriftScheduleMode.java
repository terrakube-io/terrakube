package io.terrakube.api.rs.workspace;

/**
 * How scheduled drift detection runs are triggered for an opted-in workspace.
 */
public enum DriftScheduleMode {
    NIGHTLY_BATCH,
    CUSTOM
}
