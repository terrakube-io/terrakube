package io.terrakube.api.plugin.scheduler.job.tcl.executor;

import io.terrakube.api.plugin.token.dynamic.DynamicCredentialsException;
import io.terrakube.api.plugin.vcs.provider.exception.VcsTokenAcquisitionException;

import java.util.List;

// These messages are visible through bearer log URLs. Only fixed text belongs here.
public enum DispatchDiagnostic {
    SUBMISSION("Executor submission failed. See the Terrakube API log for details."),
    VARIABLES("Could not prepare the Terraform job variables."),
    VCS_TOKEN("Could not acquire a VCS access token."),
    DYNAMIC_CREDENTIALS("Could not prepare dynamic credentials."),
    VAULT_ADDRESS("Vault dynamic credentials: VAULT_ADDR is not set"),
    VAULT_ROLE("Vault dynamic credentials: WORKLOAD_IDENTITY_VAULT_ROLE is not set"),
    SIGNING_KEY("DynamicCredentialPrivateKeyPath is not set");

    private static final List<DispatchDiagnostic> MISSING_SETTINGS = List.of(VAULT_ADDRESS, VAULT_ROLE, SIGNING_KEY);
    private final String detail;

    DispatchDiagnostic(String detail) {
        this.detail = detail;
    }

    public String message() {
        return "Error sending to executor: " + detail;
    }

    static DispatchDiagnostic fromCause(Throwable cause) {
        if (cause instanceof VcsTokenAcquisitionException) {
            return VCS_TOKEN;
        }
        if (cause instanceof DynamicCredentialsException) {
            for (DispatchDiagnostic setting : MISSING_SETTINGS) {
                if (setting.detail.equals(cause.getMessage())) {
                    return setting;
                }
            }
            return DYNAMIC_CREDENTIALS;
        }
        return SUBMISSION;
    }

    // Older rows may contain the original exception text.
    public static String safeStoredMessage(String stored) {
        for (DispatchDiagnostic diagnostic : values()) {
            if (diagnostic.message().equals(stored)) {
                return stored;
            }
        }
        return SUBMISSION.message();
    }
}
