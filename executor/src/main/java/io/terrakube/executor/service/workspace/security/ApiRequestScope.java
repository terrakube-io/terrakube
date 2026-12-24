package io.terrakube.executor.service.workspace.security;

import io.terrakube.executor.service.mode.TerraformJob;

import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The job a request to the Terrakube API is about.
 *
 * <p>The executor never presents an identity of its own to the API: every request carries a token that
 * names one job, and the API accepts it for that job, its workspace and its organization only (see
 * {@code ExecutorServiceScope} in the api module). The job is found, in this order, in
 * <ol>
 *   <li>the request path, for the requests that name their job ({@code /organization/{id}/job/{id}},
 *       {@code /context/v1/{id}}, {@code /logs/{id}/...});</li>
 *   <li>a job set around the call with {@link #callForJob}, for a request whose path names none;</li>
 *   <li>the job the calling thread is running ({@link JobContextHolder}).</li>
 * </ol>
 * A request with no job in any of them is not sent.
 */
public final class ApiRequestScope {

    /** The job of a request. The organization and the step are sent along when they are known. */
    public record Scope(String organizationId, String jobId, String stepId) {
    }

    private static final Pattern ORGANIZATION = Pattern.compile("/organization/([^/?#]+)");
    private static final Pattern JOB = Pattern.compile("/job/(\\d+)(?=[/?#]|$)");
    private static final Pattern STEP = Pattern.compile("/step/([^/?#]+)");
    private static final Pattern CONTEXT_OR_LOGS = Pattern.compile("/(?:context/v1|logs)/(\\d+)(?=[/?#]|$)");

    private static final ThreadLocal<Scope> EXPLICIT = new ThreadLocal<>();

    private ApiRequestScope() {
    }

    /** The job the request to {@code path} is about, or null when there is none. */
    public static Scope resolve(String path) {
        Scope fromPath = fromPath(path);
        if (fromPath != null) {
            return fromPath;
        }
        Scope explicit = EXPLICIT.get();
        if (explicit != null) {
            return explicit;
        }
        TerraformJob running = JobContextHolder.get();
        if (running != null && !isBlank(running.getJobId())) {
            return new Scope(running.getOrganizationId(), running.getJobId(), running.getStepId());
        }
        return null;
    }

    /**
     * The job a path names, or null when it names none. For a caller whose requests always name their job:
     * unlike {@link #resolve} it never falls back to the job the thread happens to run.
     */
    public static Scope fromPath(String path) {
        if (path == null) {
            return null;
        }
        String job = first(JOB, path);
        if (job != null) {
            return new Scope(first(ORGANIZATION, path), job, first(STEP, path));
        }
        job = first(CONTEXT_OR_LOGS, path);
        return job == null ? null : new Scope(null, job, null);
    }

    /** Runs a call to the API on behalf of one job, for a request whose path does not name it. */
    public static <T> T callForJob(String organizationId, String jobId, Supplier<T> call) {
        return callForJob(organizationId, jobId, null, call);
    }

    /** Runs a call to the API on behalf of one job and step, for a request whose path does not name it. */
    public static <T> T callForJob(String organizationId, String jobId, String stepId, Supplier<T> call) {
        Scope previous = EXPLICIT.get();
        EXPLICIT.set(new Scope(organizationId, jobId, stepId));
        try {
            return call.get();
        } finally {
            if (previous == null) {
                EXPLICIT.remove();
            } else {
                EXPLICIT.set(previous);
            }
        }
    }

    /** As {@link #callForJob}, for a call that returns nothing. */
    public static void runForJob(String organizationId, String jobId, Runnable call) {
        callForJob(organizationId, jobId, () -> {
            call.run();
            return null;
        });
    }

    private static String first(Pattern pattern, String path) {
        Matcher matcher = pattern.matcher(path);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
