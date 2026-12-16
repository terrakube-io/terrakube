package io.terrakube.api.plugin.scheduler.job.tcl.executor;

public class ExecutionException extends Exception {
    private final DispatchDiagnostic diagnostic;

    public DispatchDiagnostic getDiagnostic() {
        return diagnostic;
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
