package io.terrakube.api.plugin.scheduler.job.tcl.executor;

import io.terrakube.api.plugin.vcs.OAuthUnavailableException;

public class ExecutionException extends Exception {
    private final DispatchDiagnostic diagnostic;

    public DispatchDiagnostic getDiagnostic() {
        return diagnostic;
    }

    public static ExecutionException fromOAuth(OAuthUnavailableException failure) {
        return failure.requiresReconnect()
                ? new ExecutionException(failure.getMessage(), failure)
                : new DispatchRetryableException(failure.getMessage(), failure, null);
    }

    public ExecutionException(Throwable cause) {
        super(cause);
        diagnostic = DispatchDiagnostic.fromCause(cause);
    }

    public ExecutionException(String message) {
        this(message, null);
    }

    public ExecutionException(String message, Throwable cause) {
        this(message, cause, DispatchDiagnostic.fromCause(cause));
    }

    ExecutionException(String message, Throwable cause, DispatchDiagnostic diagnostic) {
        super(message, cause);
        this.diagnostic = diagnostic;
    }
}
