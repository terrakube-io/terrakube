package io.terrakube.api.plugin.scheduler.job.tcl.executor;

// Thrown when the executor pool could not be reached or a transport/gateway failure prevented
// receiving an acknowledgement. Pre-acceptance failures (mayHaveBeenAccepted == false: connection
// refused, DNS failure, HTTP 503 capacity gate) never entered an executor's job submission path,
// so callers can release the step's dispatch claim immediately. Ambiguous post-send failures
// (mayHaveBeenAccepted == true: read/response timeout, premature close after write, HTTP 502/504)
// may have already been accepted by an executor, so callers retain the dispatch claim.
//
// targetUnreachable separates an executor that answered but is full (HTTP 503: it rings the
// capacity doorbell as soon as a slot frees up) from one that did not answer at all or only
// through a failing gateway (it will not ring, so waking its queue again right away is wasted).
public class ExecutorUnavailableException extends ExecutionException {
    private final boolean mayHaveBeenAccepted;
    private final boolean targetUnreachable;

    public ExecutorUnavailableException(Throwable cause) {
        this(cause != null ? cause.getMessage() : null, cause, false);
    }

    public ExecutorUnavailableException(String message) {
        this(message, null, false);
    }

    public ExecutorUnavailableException(String message, Throwable cause, boolean mayHaveBeenAccepted) {
        this(message, cause, mayHaveBeenAccepted, false);
    }

    public ExecutorUnavailableException(String message, Throwable cause, boolean mayHaveBeenAccepted,
            boolean targetUnreachable) {
        super(message, cause);
        this.mayHaveBeenAccepted = mayHaveBeenAccepted;
        this.targetUnreachable = targetUnreachable;
    }

    public boolean mayHaveBeenAccepted() {
        return mayHaveBeenAccepted;
    }

    public boolean targetUnreachable() {
        return targetUnreachable;
    }
}
