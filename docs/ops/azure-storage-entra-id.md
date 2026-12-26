# Azure Blob Storage without an account key

The api, registry and executor can reach Azure Blob Storage with Microsoft Entra ID instead of the storage account key, for example with AKS Workload Identity or a managed identity. A configured key is used exactly as before.

## Configuration

Leave the key empty. The other storage settings stay as they are, and the account name must be set:

| Component | Leave empty | Account name |
| --- | --- | --- |
| api, registry | `AzureAccountKey` | `AzureAccountName` |
| executor | `AzureTerraformStateStorageAccessKey` and `AzureTerraformStateStorageAccessKeyFile` | `AzureTerraformStateStorageAccountName` |

Without a key, each component connects to `https://<account>.blob.core.windows.net` with `DefaultAzureCredential`, which takes the identity from Workload Identity (`AZURE_CLIENT_ID`, `AZURE_TENANT_ID`, `AZURE_FEDERATED_TOKEN_FILE`), a managed identity, the `AZURE_*` variables of a service principal or the Azure CLI. A missing account name stops the component at startup, and so does an `AzureTerraformStateStorageAccessKeyFile` that points to a missing file.

## Role assignments

Give each identity `Storage Blob Data Contributor` on the containers it uses, not on the storage account. The containers depend on how the executor gets its credentials, see [Operating zero-secret executors](zero-secret-executor.md):

| Identity | Legacy executor credentials | Bootstrap mode |
| --- | --- | --- |
| api | `tfstate`, `tfoutput`, `content`, `registry` | `tfstate`, `tfoutput`, `content`, `registry`, `tfbinary` |
| registry | `registry` | `registry` |
| executor | `tfstate`, `tfoutput`, `tfbinary` | none |

Create the containers before you assign the roles. A component only creates a container that is missing, and a role on a container cannot allow that. The registry needs one more role for the download redirect, see [Registry download redirect](#registry-download-redirect).

The Terraform and OpenTofu code of every workspace runs in the executor and can use the executor identity (the federated token or the managed identity of its pod). Never assign that identity on the storage account. With legacy executor credentials, workspace code cannot reach the `registry` and `content` containers. It can still reach `tfstate` and `tfoutput`, which hold the plans, state and outputs of all workspaces, because the executor writes plans, state history and outputs there itself.

In bootstrap mode the executor uses `TerraformStateType=ApiTerraformStateImpl` and has no storage settings. The API stores plans, state and outputs for it and keeps the binary cache in `tfbinary`, so give the executor identity no Blob role. Workspace code then cannot reach the storage account through it. Without a key the API cannot sign SAS URLs, so plans, artifacts and binaries stream through the API instead of going directly between the executor and storage, see [Transfers and cache](zero-secret-executor.md#transfers-and-cache).

## Terraform state

Without a key, the executor always uses the Terrakube HTTP state backend, as if `TerraformStateHttpBackend=true` were set. Terraform and OpenTofu read and write the state through the Terrakube API with a token scoped to the workspace, and the API reads and writes it with its own identity. Terraform never signs in to the storage account, so workspace `ARM_*` variables and Azure dynamic credentials only change the identity of the providers. `AzureTerraformStateResourceGroup` and `AzureTerraformStateStorageContainerName` are not used in this mode.

The API keeps the state of a workspace in `tfstate/<organization id>/<workspace id>/terraform.tfstate`, the same blob the azurerm backend used when `AzureTerraformStateStorageContainerName` was `tfstate`. If an existing installation used another container, copy those blobs to `tfstate` before you remove the key.

With an account key nothing changes: the generated `azure_backend_override.tf` uses `access_key`, unless `TerraformStateHttpBackend=true`.

## Registry download redirect

With `AzureBlobPresignedRedirectEnabled=true` and no key, the `module.zip` redirect carries a user delegation SAS instead of a service SAS. The registry requests a user delegation key once and reuses it. Each key is valid for the SAS expiry plus one hour and is renewed ten minutes before it would stop covering a new SAS; while one request renews it, the others keep signing with the current key.

Requesting the key needs `Microsoft.Storage/storageAccounts/blobServices/generateUserDelegationKey/action` on the storage account, which a role on the `registry` container does not give. Also assign `Storage Blob Delegator` to the registry identity on the storage account: it allows only that action and gives no access to blobs. The SAS grants no more than the registry identity may do in the `registry` container. See [Registry direct storage download](registry-direct-storage-download.md) for the redirect itself.
