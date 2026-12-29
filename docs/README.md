# Terrakube repository docs

The full user and administrator documentation is at [docs.terrakube.io](https://docs.terrakube.io/). The pages in this folder go with the code in this repository: operational runbooks and reference for behaviour that is easier to explain next to the source.

## Operations

| Page | Read it when |
| --- | --- |
| [Read-only MCP](ops/mcp.md) | You want to connect Codex, review generated reads or validate the OAuth flow. |
| [Executor log output](ops/executor-log-output.md) | You want to know where step output goes and which settings control it. |
| [Live output stream protocol](ops/live-output-stream-protocol.md) | You are writing a client for the live output streams, or debugging a stream that reconnects or closes. |
| [Output delivery contract](ops/output-delivery-contract.md) | You want to know what output survives an executor dying, and what can still be lost. |
| [Structured output spool recovery](ops/structured-output-spool-recovery.md) | You are upgrading the API and executors, or a step's structured result is missing after an outage. |
| [Inactive runs and approval timeouts](ops/inactive-jobs-and-approval-timeouts.md) | Runs are being closed automatically, or a run is stuck waiting for approval. |
| [Zero-pending job reconciliation](ops/zero-pending-job-reconciliation.md) | A run is stuck with nothing left to execute and the executor queue is blocked. |
| [Per-job Terraform variables](ops/job-variables.md) | You want to pass `TF_VAR_*` values to a single run. |
| [SSH host key verification](ops/ssh-host-key-verification.md) | A git clone over SSH is refused because of its host key, or you use a self-hosted git server over SSH. |
| [Execution settings](ops/execution-settings.md) | You want to configure inherited execution modes and agent pools. |
| [Resource-specific policy exemptions](ops/policy-exemptions.md) | You want to waive one Terraform resource or are upgrading an executor fleet. |
| [JVM direct memory limit](ops/jvm-direct-memory.md) | A service logs `OutOfDirectMemoryError`, or a container stops starting after an image upgrade because the memory calculator runs out of room. |
| [Request header size](ops/api-request-header-size.md) | The UI shows "Network Error" or `terraform init` fails for users in many groups, or the API or the registry logs `Request header is too large`. |
| [API response compression](ops/api-response-compression.md) | A plan or apply's structured output or a large JSON:API response is slow to load, or you want to know what compresses and what deliberately does not. |
| [Single-domain route table](single-domain/README.md) | You add an endpoint under a new root path, or change single-domain routing. |
| [Module version refresh](ops/module-version-refresh.md) | A new module tag does not show up as a version, a module page shows a refresh error, or you are upgrading from the fixed refresh interval. |
| [Choosing a registry version](ops/registry-versions.md) | You want to install a stable module or provider, try a prerelease or check why a package is missing. |
| [Registry caching and revalidation](ops/registry-caching.md) | You want to know how long the registry caches module and provider lookups, how `ETag` and `Cache-Control` behave, or why a module's download count lags. |
| [Registry direct storage download](ops/registry-direct-storage-download.md) | You want module downloads to go straight to object storage instead of through the registry. |
| [Publishing custom providers](ops/registry-provider-publishing.md) | You want to publish a provider your organization built, sign it, install it, or size the API and its storage for it. |
| [Registry provider network mirror](ops/registry-provider-mirror.md) | You want Terraform or OpenTofu to install providers through the registry, from uploaded files or by pull-through from a public registry. |
| [Registry UTF-8 file names](ops/registry-utf8-filenames.md) | A module repository with non-ASCII file names fails to clone in the registry and you need a custom registry image with UTF-8 locale support. |
| [Azure Blob Storage without an account key](ops/azure-storage-entra-id.md) | You want the api, registry and executor to use Microsoft Entra ID (for example AKS Workload Identity) instead of the storage account key. |
| [VCS token scoping](ops/vcs-token-scoping.md) | You are upgrading across GHSA-fxjf-772v-rcc7, a private Git submodule fails to clone, or a template script expects `$accessToken`. |

## Templates

| Page | Read it when |
| --- | --- |
| [Plan artifacts](templates/plan-artifacts.md) | The apply step cannot find a file that the plan step built. |
| [Require a saved plan](templates/require-saved-plan.md) | You want an apply step to run only from the plan that was saved for the job. |

## Contributing

| Page | Read it when |
| --- | --- |
| [Repository code map](contributing/code-map.md) | You want to know where services and features live, how a run flows from API to executor, or which classes have the highest coupling. |

## Contributing to these pages

* Use sentence case for titles and headings, and give every code block a language (`text` if there is none).
* Link to other pages with relative paths so the links work in a clone.
* Put images in `docs/images/` and give each one alt text.
