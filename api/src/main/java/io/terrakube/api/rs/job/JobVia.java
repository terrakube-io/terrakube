package io.terrakube.api.rs.job;

/**
 * {@link #value} is what gets persisted in {@code Job.via} and shown in the UI; it must stay
 * stable regardless of the constant name so historical job records keep matching.
 */
public enum JobVia {
   UI("UI"),
   CLI("CLI"),
   GITHUB("Github"),
   GITLAB("Gitlab"),
   BITBUCKET("Bitbucket"),
   AZURE_DEVOPS("AzureDevops"),
   SCHEDULE("Schedule"),
   /** Legacy OPA policy drift evaluation runs created by PolicyDriftEvaluationJob. */
   DRIFT("Drift"),
   /** Workspace Terraform/OpenTofu drift detection runs. */
   WORKSPACE_DRIFT("WorkspaceDrift"),
   /** Workspace Terraform/OpenTofu opt-in auto-remediation runs. */
   WORKSPACE_DRIFT_REMEDIATE("WorkspaceDriftRemediate"),
   RUN_TRIGGER("RunTrigger");

   private final String value;

   JobVia(String value) {
      this.value = value;
   }

   public String getValue() {
      return value;
   }
}
