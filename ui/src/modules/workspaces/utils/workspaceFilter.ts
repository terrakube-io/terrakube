export enum WorkspaceStatusFilter {
  All = "All",
  NeverExecuted = "NeverExecuted",
}

export enum PolicyComplianceFilter {
  All = "All",
  Compliant = "COMPLIANT",
  NonCompliant = "NON_COMPLIANT",
  Exempted = "EXEMPTED",
  Unknown = "UNKNOWN",
}

export enum DriftStatusFilter {
  All = "All",
  Drifted = "drifted",
  Clean = "clean",
  Enabled = "enabled",
  AutoPaused = "auto_paused",
}
