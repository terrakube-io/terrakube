package io.terrakube.executor.plugin.tfstate.configuration;

public enum TerraformStateType {
    AzureTerraformStateImpl,
    AwsTerraformStateImpl,

    GcpTerraformStateImpl,
    LocalTerraformStateImpl,
    HttpTerraformStateImpl,
    /** Live state over the HTTP backend, everything else (plans, history, artifacts, output) through the API. */
    ApiTerraformStateImpl
}
