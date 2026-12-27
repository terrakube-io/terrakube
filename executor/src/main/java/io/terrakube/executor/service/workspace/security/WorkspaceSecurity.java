package io.terrakube.executor.service.workspace.security;

public interface WorkspaceSecurity {

    /**
     * Writes the Terraform CLI configuration of one step, with the runner token of that step. There are no
     * credentials for a workspace alone: they would carry a runner token that names no job and no step.
     */
    void addTerraformCredentials(String organizationId, String organizationName, String workspaceId,
                                 String jobId, String stepId);

    default void addTerraformCredentials(String organizationId, String workspaceId, String jobId, String stepId) {
        addTerraformCredentials(organizationId, null, workspaceId, jobId, stepId);
    }

    /**
     * The runner token of one step: what the Terraform CLI and the scripts of a job present to the API.
     * It names the workspace, so the API treats it as a runner and stops accepting it when the step ends.
     * There is no runner token for a workspace alone: the API refuses one that names no job and no step.
     */
    String generateAccessToken(int minutes, String organizationId, String workspaceId, String jobId, String stepId);

    /**
     * The token the executor itself presents to the API for one job. It is never handed to the code a job
     * runs. The API accepts it for the job it names, for that job's workspace and organization, and for the
     * step it names when it changes a step. There is no token of the executor that names no job.
     *
     * @param organizationId the organization of the job, or null when the caller does not know it
     * @param jobId          the job the request is about, required
     * @param stepId         the step the request changes, or null
     */
    String generateServiceToken(int minutes, String organizationId, String jobId, String stepId);

    /** Temporary registry configuration for one managed init or custom script. Legacy workers use the existing CLI file. */
    default java.nio.file.Path initCredentials(io.terrakube.executor.service.mode.TerraformJob job)
            throws java.io.IOException {
        return null;
    }

    /** API-only configuration for remote state reads during a managed command. */
    default java.nio.file.Path remoteStateCredentials(io.terrakube.executor.service.mode.TerraformJob job)
            throws java.io.IOException {
        return null;
    }

    default String stateToken(String workspaceId, String jobId, String stepId) {
        return null;
    }

    default void cleanTerraformCredentials() {
    }
}
