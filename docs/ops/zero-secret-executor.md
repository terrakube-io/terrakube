# Operating zero-secret executors

The default deployment still uses legacy credentials. Bootstrap mode moves deployment credentials to the API. A workspace can still supply its own secrets. Separate persistent pools by trust boundary. A process left by one run can affect later runs under the same user. Use ephemeral workers with separate storage and restricted cloud identities for untrusted workloads. A shared writable plugin PVC also crosses trust boundaries.

## Rollout

1. Back up the database and cache, test restore, and upgrade API and registry with bootstrap disabled. Apply the additive Liquibase changes. Upgrade executors to compatible images. Drain old dispatches before changing authentication. Do not route a bootstrap dispatch to a legacy executor.
2. Restrict both `/internal/v1/**` and `/api/v1/internal/**` at every ingress, gateway and alternate listener. Deny public access, permit the API and approved executor networks, and use TLS. For remote pools provide a private route or authenticated gateway. Verify reachability from each pool and denial from outside. Avoid logging authorization headers, bodies and signed query strings. Apply connection limits and rate limits to claims and refreshes.
3. Pause legacy cache writers. The first bootstrap inventory **trusts existing binaries by default**. Previously changed contents could be trusted. Set `BinaryCacheTrustExisting=false` before the first inventory if history is uncertain or writers cannot be stopped. Use isolated storage or API-only write permissions for the binary prefix/container. Rotate shared root credentials. Legacy workers that can still write there can disrupt availability and remain outside this protection.
4. Set `executor.zeroSecret.enabled=true` in Helm. For ephemeral-only execution set `api.ephemeralExecution.enabled=true`, configure the API service account, and set `executor.enabled=false`. Custom executor ConfigMaps must provide equivalent settings. Outside Helm set `ExecutorBootstrapAuthEnabled=true` on API and executor. Require all four executor settings below.

```properties
TerraformStateType=ApiTerraformStateImpl
TerraformStateHttpBackend=true
LogViaApi=true
ExecutorRedisEnabled=false
```

5. Remove legacy executor secrets, credentials, secret file paths, projections and copy containers. Check both the generated manifests and admission-mutated Pods. Keep CA and image pull credentials separate. Verify readiness, claim, managed init, plan, approval, apply, unlock, rejection hooks, logs and policy evaluation before resuming dispatch. Check [SSH host key verification](ssh-host-key-verification.md) and preserve API-side pins during rotation.
6. For rollback stop dispatch, drain or cancel bootstrap jobs, restore legacy executor credentials and matching storage settings, switch both sides back together, then restart workers and verify a canary. Keep the additive database schema and inventory. Changing the trust flag later does not re-import objects.

## Claims and access

Persistent workers claim over HTTP. For ephemeral execution the API creates a suspended Job and then stages the one-use context in Redis. The API creates an immutable Secret owned by the Job and resumes it with zero retries. A Job reader sees a required Secret reference. Anyone who can read Secrets, create Pods or exec into Pods may still access the credential. Use a dedicated namespace. External RBAC needs the existing Job permissions and Secret create for the API only. No Secret read, list or delete grant is required. Kubernetes garbage collection removes the Secret when the Job is deleted.

The default claim lifetime is 10 minutes (`ExecutorBootstrapTokenTtlMinutes`). Queue time before staging is excluded. Allow for Secret creation, scheduling, cold pulls and startup. Monitor expired attempts and suspended Jobs. Retry with a fresh dispatch. The API periodically cleans up unclaimed attempts. Check finished Job TTL and garbage collection.

The default service token lasts five minutes (`ExecutorServiceTokenTtlMinutes`). Only an active service can refresh within the original deadline. Rejection hooks get a nonrenewable window. Scripts get five minutes and remote calls one minute. Managed init creates a temporary registry credential (`ExecutorRegistryTokenTtlMinutes=15`). The HTTP state credential lasts through backend writes and unlock within `ExecutorWorkspaceTokenTtlMinutes=360`. Align this deadline with `ExecutorJobMaxDurationMinutes` and allow time for cleanup.

### Terraform CLI credentials

Upgrade the API before the executor. For managed plan, apply and destroy, the executor sets `TF_CLI_CONFIG_FILE` to a temporary API configuration. Its `remote-state-read` credential lasts at most `ExecutorWorkspaceTokenTtlMinutes` and the execution deadline. It requires an active step. A `terraform_remote_state` consumer can download the full current state of a workspace shared with it in the same organization. Check global, project and explicit sharing settings before rollout. This credential cannot write state or read historical versions.

Each Bash or Groovy command in a `customScripts` step receives one temporary registry configuration for Terraform, OpenTofu or Terragrunt. Scripts can read and copy this credential. It expires after `ExecutorRegistryTokenTtlMinutes` (15 minutes by default) or at the execution deadline, whichever comes first. There is no renewal. Run private downloads early or put them in a separate command. Approval rejection hooks receive no registry credential.

The executor removes each temporary file when its command exits. It does not write these credentials to `~/.terraformrc`.

## Upgrade compatibility for ephemeral jobs

Check workspace variables before upgrading the API, even if you keep legacy executor credentials. Both legacy and zero-secret jobs enforce these rules.

- For `EPHEMERAL_CONFIG_ENVFROM_CONFIG_MAP`, approve the map name and list the permitted keys in `io.terrakube.executor.ephemeral.allowed-job-env-vars`. An empty key list rejects the job. Only approved keys are projected. Operator-selected platform maps still use full `envFrom`.
- For `EPHEMERAL_CONFIG_MAP_MOUNT_PATH`, the default destinations are `/data` and its descendants. For `TF_PLUGIN_CACHE_DIR`, the defaults are `/home/cnb/.terraform.d/plugin-cache` and `/opt/terrakube/cache`. Approve each extra destination, including each `/tmp/...` subdirectory, in the matching list. The `/tmp` root remains blocked.
- For the read-only `/mnt/platform/bindings/ca-certificates` mount, approve the ConfigMap name and set `trustedCaConfigMap` to that same name. A path entry alone cannot grant the exception.

For example, the following Helm values allow a workspace to select `job-options` for the `BUILD_REGION` key and mount `company-ca` at the certificate path. Replace the example names and paths with only those your jobs need.

```yaml
api:
  ephemeralExecution:
    allowedConfigMaps: [job-options, company-ca]
    allowedJobEnvVars: [BUILD_REGION]
    trustedCaConfigMap: company-ca
    allowedConfigMapMountPaths: [/tmp/job-options]
    allowedPluginCacheMountPaths: [/tmp/plugin-cache]
```

## Worker settings

The API reads comma-separated lists via these environment variables. Check existing workspaces before upgrading.

| Setting | Default and use |
| --- | --- |
| `ExecutorEphemeralAutomountServiceAccountToken` | false. Grant only necessary workload identity permissions. |
| `ExecutorEphemeralAllowedServiceAccounts`, `ExecutorEphemeralAllowedConfigMaps`, `ExecutorEphemeralAllowedPvcClaims` | Empty. Approve names explicitly and restrict who can edit the referenced resources. Trust the full contents of platform envFrom maps. For workspace-selected maps only keys in `ExecutorEphemeralAllowedJobEnvVars` are projected. Use one map per set of keys. |
| `ExecutorEphemeralAllowedJobEnvVars` | Empty. Runtime and platform settings cannot be enabled through this list. |
| `ExecutorEphemeralAllowWorkspaceProxyEnvVars` | false. A proxy can redirect traffic. |
| `ExecutorEphemeralAllowedConfigMapMountPaths` | Extra exact destinations beyond /data and descendants. |
| `ExecutorEphemeralAllowedPluginCacheMountPaths` | Extra exact destinations beyond /home/cnb/.terraform.d/plugin-cache and /opt/terrakube/cache. |
| `ExecutorEphemeralTrustedCaConfigMap` | Set the approved map name for the read-only /mnt/platform/bindings/ca-certificates exception. |

Leave `ExecutorEphemeralAllowWorkspaceServiceAccountOverride`, `ExecutorEphemeralAllowWorkspaceConfigMapOverride` and `ExecutorEphemeralAllowWorkspacePvcOverride` false. These switches broaden source selection. Protected paths and their parents remain blocked.

## Transfers and cache

The API authenticates artifact uploads and spools them to temporary storage. Budget 512 MiB per concurrent upload by default (`ExecutorStorageMaxArtifactBytes`). Plan and output limits default to 100 MiB each. Monitor temporary disk, API bandwidth and ingress body limits. Cloud plan and JSON downloads use signed GETs capped by token expiry and `ExecutorStoragePlanUrlTtlSeconds=300`. Provide executor connectivity to storage. For private stores set `TERRAKUBE_STORAGE_API_STREAMING=true` on the job. Local plans and cloud plans without a signed URL stream through the API. This includes signing failures such as missing signing permissions. The API limits concurrent plan streams to eight per instance and returns HTTP 429 when all slots are busy. If the executor receives a signed URL but the subsequent cloud GET fails, it does not automatically switch modes. Align proxy timeouts with `ExecutorStreamTimeout` (10 minutes for MVC async transfers).

The clustered Quartz job imports the existing cache once. A trusted sidecar may supply the initial executable SHA-256. Without one the API hashes a pinned cloud object at first use or downloads a verified upstream copy. Later requests require a database digest. The executor verifies the downloaded bytes. Hourly checks compare S3 ETag/version, GCS generation, Azure ETag or local file attributes. These are change indicators. A changed object is rechecked or rebuilt. A different upstream digest requires operator investigation. Review inspection errors, repair warnings and download failures. Protect the database and monitor cache growth. No automatic eviction is provided.

Warm-up uses recent execution evidence from jobs updated in the last `BinaryCacheWarmDays=30` days, most recent first. Zero disables warm-up. Set `BinaryCachePlatforms=linux_amd64,linux_arm64` for mixed Linux pools. `BinaryCacheAllowedOs` defaults to linux. Development setup also allows darwin. Default download capacity is three workers and 32 queued requests per replica. Each distinct missing coordinate consumes one of five misses per job per hour. A Redis lease coordinates live and background downloads. Configure retention separately.

## Development

Run the normal development setup for bootstrap mode or pass `--legacy-executor` for legacy. VS Code restores disposable credentials from local API settings only for a legacy restart. Keep generated environment files private. Test both modes when changing the claim protocol or dispatch settings.

## Configuration reference

These settings apply to the API. Helm emits the gateway settings in bootstrap mode. The ephemeral section applies to both modes. Durations use the unit in the key, except the MVC timeout which accepts Spring duration syntax. Limits ending in Bytes are per object. Set `ExecutorBootstrapRefreshLeadSeconds` through `executor.zeroSecret.refreshLeadSeconds` to change the executor's 60-second refresh lead.

| Spring property | Environment variable | Helm value | Default |
|---|---|---|---|
| `io.terrakube.executor.bootstrap-auth.ttl-minutes` | `ExecutorBootstrapTokenTtlMinutes` | `api.executorGateway.ExecutorBootstrapTokenTtlMinutes` | `10` |
| `io.terrakube.internal.executor-service-token-ttl-minutes` | `ExecutorServiceTokenTtlMinutes` | `api.executorGateway.ExecutorServiceTokenTtlMinutes` | `5` |
| `io.terrakube.internal.workspace-token-ttl-minutes` | `ExecutorWorkspaceTokenTtlMinutes` | `api.executorGateway.ExecutorWorkspaceTokenTtlMinutes` | `360` |
| `spring.mvc.async.request-timeout` | `ExecutorStreamTimeout` | `api.executorGateway.ExecutorStreamTimeout` | `10m` |
| `io.terrakube.internal.registry-token-ttl-minutes` | `ExecutorRegistryTokenTtlMinutes` | `api.executorGateway.ExecutorRegistryTokenTtlMinutes` | `15` |
| `io.terrakube.executor.ephemeral.automount-service-account-token` | `ExecutorEphemeralAutomountServiceAccountToken` | `api.ephemeralExecution.automountServiceAccountToken` | `false` |
| `io.terrakube.executor.ephemeral.allow-workspace-service-account-override` | `ExecutorEphemeralAllowWorkspaceServiceAccountOverride` | `api.ephemeralExecution.allowWorkspaceServiceAccountOverride` | `false` |
| `io.terrakube.executor.ephemeral.allowed-service-accounts` | `ExecutorEphemeralAllowedServiceAccounts` | `api.ephemeralExecution.allowedServiceAccounts` | `empty` |
| `io.terrakube.executor.ephemeral.allow-workspace-proxy-env-vars` | `ExecutorEphemeralAllowWorkspaceProxyEnvVars` | `api.ephemeralExecution.allowWorkspaceProxyEnvVars` | `false` |
| `io.terrakube.executor.ephemeral.allowed-job-env-vars` | `ExecutorEphemeralAllowedJobEnvVars` | `api.ephemeralExecution.allowedJobEnvVars` | `empty` |
| `io.terrakube.executor.ephemeral.allow-workspace-config-map-override` | `ExecutorEphemeralAllowWorkspaceConfigMapOverride` | `api.ephemeralExecution.allowWorkspaceConfigMapOverride` | `false` |
| `io.terrakube.executor.ephemeral.allowed-config-maps` | `ExecutorEphemeralAllowedConfigMaps` | `api.ephemeralExecution.allowedConfigMaps` | `empty` |
| `io.terrakube.executor.ephemeral.allowed-config-map-mount-paths` | `ExecutorEphemeralAllowedConfigMapMountPaths` | `api.ephemeralExecution.allowedConfigMapMountPaths` | `empty` |
| `io.terrakube.executor.ephemeral.allowed-plugin-cache-mount-paths` | `ExecutorEphemeralAllowedPluginCacheMountPaths` | `api.ephemeralExecution.allowedPluginCacheMountPaths` | `empty` |
| `io.terrakube.executor.ephemeral.trusted-ca-config-map` | `ExecutorEphemeralTrustedCaConfigMap` | `api.ephemeralExecution.trustedCaConfigMap` | `empty` |
| `io.terrakube.executor.ephemeral.allow-workspace-pvc-override` | `ExecutorEphemeralAllowWorkspacePvcOverride` | `api.ephemeralExecution.allowWorkspacePvcOverride` | `false` |
| `io.terrakube.executor.ephemeral.allowed-pvc-claims` | `ExecutorEphemeralAllowedPvcClaims` | `api.ephemeralExecution.allowedPvcClaims` | `empty` |
| `io.terrakube.storage.internal.max-artifact-bytes` | `ExecutorStorageMaxArtifactBytes` | `api.executorGateway.ExecutorStorageMaxArtifactBytes` | `536870912` |
| `io.terrakube.storage.internal.max-plan-bytes` | `ExecutorStorageMaxPlanBytes` | `api.executorGateway.ExecutorStorageMaxPlanBytes` | `104857600` |
| `io.terrakube.storage.internal.max-output-bytes` | `ExecutorStorageMaxOutputBytes` | `api.executorGateway.ExecutorStorageMaxOutputBytes` | `104857600` |
| `io.terrakube.storage.internal.presigned-url-ttl-seconds` | `ExecutorStoragePresignedUrlTtlSeconds` | `api.executorGateway.ExecutorStoragePresignedUrlTtlSeconds` | `900` |
| `io.terrakube.storage.internal.plan-url-ttl-seconds` | `ExecutorStoragePlanUrlTtlSeconds` | `api.executorGateway.ExecutorStoragePlanUrlTtlSeconds` | `300` |
| `io.terrakube.binary-cache.trust-existing` | `BinaryCacheTrustExisting` | `api.executorGateway.BinaryCacheTrustExisting` | `true` |
| `io.terrakube.binary-cache.platforms` | `BinaryCachePlatforms` | `api.executorGateway.BinaryCachePlatforms` | `linux_amd64` |
| `io.terrakube.binary-cache.warm-days` | `BinaryCacheWarmDays` | `api.executorGateway.BinaryCacheWarmDays` | `30` |
| `io.terrakube.binary-cache.max-misses-per-job` | `BinaryCacheMaxMissesPerJob` | `api.executorGateway.BinaryCacheMaxMissesPerJob` | `5` |
| `io.terrakube.binary-cache.max-concurrent-downloads` | `BinaryCacheMaxConcurrentDownloads` | `api.executorGateway.BinaryCacheMaxConcurrentDownloads` | `3` |
| `io.terrakube.binary-cache.max-queued-downloads` | `BinaryCacheMaxQueuedDownloads` | `api.executorGateway.BinaryCacheMaxQueuedDownloads` | `32` |
| `io.terrakube.binary-cache.failure-ttl-seconds` | `BinaryCacheFailureTtlSeconds` | `api.executorGateway.BinaryCacheFailureTtlSeconds` | `60` |
| `io.terrakube.binary-cache.presigned-url-ttl-seconds` | `BinaryCachePresignedUrlTtlSeconds` | `api.executorGateway.BinaryCachePresignedUrlTtlSeconds` | `900` |
| `io.terrakube.binary-cache.retry-after-seconds` | `BinaryCacheRetryAfterSeconds` | `api.executorGateway.BinaryCacheRetryAfterSeconds` | `5` |
| `io.terrakube.binary-cache.download-timeout-seconds` | `BinaryCacheDownloadTimeoutSeconds` | `api.executorGateway.BinaryCacheDownloadTimeoutSeconds` | `120` |
| `io.terrakube.binary-cache.allowed-os` | `BinaryCacheAllowedOs` | `api.executorGateway.BinaryCacheAllowedOs` | `linux` |
| `io.terrakube.binary-cache.block-private-redirects` | `BinaryCacheBlockPrivateRedirects` | `api.executorGateway.BinaryCacheBlockPrivateRedirects` | `true` |
| `io.terrakube.binary-cache.max-archive-bytes` | `BinaryCacheMaxArchiveBytes` | `api.executorGateway.BinaryCacheMaxArchiveBytes` | `268435456` |
| `io.terrakube.binary-cache.max-checksum-bytes` | `BinaryCacheMaxChecksumBytes` | `api.executorGateway.BinaryCacheMaxChecksumBytes` | `1048576` |
| `io.terrakube.binary-cache.max-extracted-bytes` | `BinaryCacheMaxExtractedBytes` | `api.executorGateway.BinaryCacheMaxExtractedBytes` | `536870912` |
| `io.terrakube.binary-cache.terraform-base-url` | `BinaryCacheTerraformBaseUrl` | `api.executorGateway.BinaryCacheTerraformBaseUrl` | `https://releases.hashicorp.com/terraform` |
| `io.terrakube.binary-cache.tofu-base-url` | `BinaryCacheTofuBaseUrl` | `api.executorGateway.BinaryCacheTofuBaseUrl` | `https://github.com/opentofu/opentofu/releases/download` |
| `io.terrakube.binary-cache.opa-base-url` | `BinaryCacheOpaBaseUrl` | `api.executorGateway.BinaryCacheOpaBaseUrl` | `https://openpolicyagent.org/downloads` |
| `io.terrakube.binary-cache.infracost-base-url` | `BinaryCacheInfracostBaseUrl` | `api.executorGateway.BinaryCacheInfracostBaseUrl` | `https://github.com/infracost/infracost/releases/download` |

## Gateway example

For an NGINX public listener with an independent internal listener, block these prefixes on the public listener. Configure equivalent rules on every public hostname and test any path rewriting. Use the internal API Service as `AzBuilderApiUrl` or give remote workers a protected listener before applying the public deny.

```nginx
location ^~ /internal/v1/ { return 403; }
location ^~ /api/v1/internal/ { return 403; }
```

For existing custom destinations, add /ze-path to `api.ephemeralExecution.allowedConfigMapMountPaths` or /tmp/plugin-cache to `api.ephemeralExecution.allowedPluginCacheMountPaths` only after reviewing their use. These settings are independent of allowed resource names.
