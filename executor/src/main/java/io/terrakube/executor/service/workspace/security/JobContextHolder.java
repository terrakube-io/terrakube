package io.terrakube.executor.service.workspace.security;

import io.terrakube.executor.service.mode.TerraformJob;

public final class JobContextHolder {

    // Not inherited: a thread that is created while one job runs must not keep presenting that job to the
    // API (ApiRequestScope) after the next one has started.
    private static final ThreadLocal<TerraformJob> CURRENT_JOB = new ThreadLocal<>();

    private JobContextHolder() {
    }

    public static void set(TerraformJob job) {
        CURRENT_JOB.set(job);
    }

    public static TerraformJob get() {
        return CURRENT_JOB.get();
    }

    public static void clear() {
        CURRENT_JOB.remove();
    }
}
