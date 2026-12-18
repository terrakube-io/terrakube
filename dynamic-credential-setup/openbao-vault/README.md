# Setup Terrakube Dynamic Credentials (OpenBao/Vault)

## Requirements

Make sure to mount your public and private key to the API container as explained [here](https://docs.terrakube.io/user-guide/workspaces/dynamic-provider-credentials#generate-public-and-private-key)

> Mare sure the private key is in ***"pkcs8"*** format

Validate the following endpoints are working:

- https://terrakube-api.mydomain.com/.well-known/jwks
- https://terrakube-api.mydomain.com/.well-known/openid-configuration

Running openbao in development mode

```shell
bao server -dev -dev-root-token-id="dev-only-token" 
```

Use the following openbao policy called `terrakube-policy.hcl`

```terraform
# Allow tokens to query themselves
path "auth/token/lookup-self" {
  capabilities = ["read"]
}

# Allow tokens to renew themselves
path "auth/token/renew-self" {
  capabilities = ["update"]
}

# Allow tokens to revoke themselves
path "auth/token/revoke-self" {
  capabilities = ["update"]
}

# Configure the actual secrets the token should have access to
path "shared/data/kv/creds" {
  capabilities = ["read"]
}
```

Create JWT Role using the file `vault-jwt-auth-role.json`
```json
{
  "policies": ["tfc-policy"],
  "role_type": "jwt",
  "bound_audiences": ["vault.workload.identity"],
  "bound_claims_type": "glob",
  "user_claim": "terrakube_workspace_name",
  "bound_claims": {
    "sub":"organization:simple:workspace:vault"
  },
  "token_ttl": "20m"
}
```

Adding test values, policy and jwt role to openbao with the following:
```shell
export VAULT_ADDR='http://localhost:8200'
bao login dev-only-token
bao auth enable userpass
bao write auth/userpass/users/terrakube password=p@ssw0rd
bao auth enable approle
bao write auth/approle/role/terrakube-role secret_id_ttl=10m token_ttl=20m token_max_ttl=30m
bao secrets enable -path shared -version 2 kv
bao kv put -mount shared kv/creds username=terrakube password=p@ssw0rd
bao auth enable jwt
bao write auth/jwt/config oidc_discovery_url="https://terrakube-api.platform.local" bound_issuer="https://terrakube-api.platform.local" 
bao policy write tfc-policy terrakube-policy.hcl
bao write auth/jwt/role/tfc-role @vault-jwt-auth-role.json
```

At the workspace level we need to define the following environment variables:

```shell
ENABLE_DYNAMIC_CREDENTIALS_VAULT=true
WORKLOAD_IDENTITY_VAULT_AUDIENCE=vault.workload.identity
VAULT_ADDR=http://localhost:8200
WORKLOAD_IDENTITY_VAULT_ROLE=tfc-role
```

Use `true` to enable dynamic credentials. Legacy values such as `1` or an empty value remain enabled for compatibility. Remove the flag or set it explicitly to `false` (case-insensitive, ignoring surrounding whitespace) to disable dynamic credentials. An enabled workspace is not dispatched unless credential generation succeeds.

![image](https://github.com/user-attachments/assets/ac15200f-5728-4a81-8aa6-69de5ad7bbb0)

Now running cli driven workflow with the following terraform code to test

```terraform
terraform {
  cloud {
    hostname = "terrakube-api.platform.local"
    organization = "simple"
    workspaces {
      name = "vault"
    }
  }
}

provider vault {
  skip_tls_verify = true
  skip_child_token = true
  }

data "vault_kv_secret_v2" "password" {
  mount = "shared"
  name  = "kv/creds"
}
```

It will show the following:

```shell
user@pop-os:~/git/terrakube/vault$ terraform plan

Running plan in Terraform Cloud. Output will stream here. Pressing Ctrl-C
will stop streaming the logs, but will not stop the plan running remotely.

Preparing the remote plan...

To view this run in a browser, visit:
https://terrakube-api.platform.local/app/simple/vault/runs/run-1

Waiting for the plan to start...

***************************************
Running Terraform PLAN
***************************************
data.vault_kv_secret_v2.password: Reading...
data.vault_kv_secret_v2.password: Read complete after 0s [id=shared/data/kv/creds]

No changes. Your infrastructure matches the configuration.
```

## Project claim

When the workspace belongs to a project, the JWT also carries a `terrakube_project_name` claim. You can bind on it in the JWT role to scope access by project, for example:

```json
"bound_claims": {
  "terrakube_project_name": "my-project"
}
```

The claim is only present when the workspace has a project, so a role that binds on it will reject tokens from workspaces that are not in that project.

## Separating Plan and Apply Identities (`run_phase`)

When `DynamicCredentialRunPhaseEnabled` (`io.terrakube.dynamic.credentials.run-phase.enabled`, default `true`) is enabled, every dynamic credential token carries a `terrakube_run_phase` claim (`"plan"` or `"apply"`), and Terrakube injects `TERRAKUBE_RUN_PHASE` and `TF_VAR_terrakube_run_phase` into the step environment. `terraformApply`, `terraformDestroy`, and `customScripts` steps that follow an apply or destroy step in the same flow receive `"apply"`; `terraformPlan`, `terraformPlanDestroy`, `policyEvaluation`, and pre-apply or standalone `customScripts` steps receive `"plan"`.

Set `WORKLOAD_IDENTITY_VAULT_ROLE_PLAN` on the workspace to log in with a read-only Vault JWT role during plan steps (falling back to `WORKLOAD_IDENTITY_VAULT_ROLE` when unset), and enforce `terrakube_run_phase` in each Vault role's `bound_claims`:

```json
{
  "policies": ["tfc-read-only-policy"],
  "role_type": "jwt",
  "bound_audiences": ["vault.workload.identity"],
  "user_claim": "terrakube_workspace_name",
  "bound_claims": {
    "sub": "organization:simple:workspace:vault",
    "terrakube_run_phase": "plan"
  },
  "token_ttl": "20m"
}
```

For the apply role, bind `"terrakube_run_phase": "apply"`. If you also want `:run_phase:<phase>` appended to the JWT `sub` claim, set `ENABLE_DYNAMIC_CREDENTIALS_RUN_PHASE` strictly to `"true"` (case-insensitive; other values such as `no` or `off` leave it disabled) on the workspace. You can also select phase-specific secrets in HCL using `var.terrakube_run_phase` (via `TF_VAR_terrakube_run_phase`).

## Multiple Vault configurations

A workspace can log in to several Vault/OpenBao servers or namespaces in the same run, each with its own JWT auth mount and role. The default configuration above stays as it is. Each additional configuration has a tag and is enabled by `ENABLE_DYNAMIC_CREDENTIALS_VAULT_<TAG>`; its settings are the default names with `_<TAG>` appended:

| Default configuration | Tagged configuration `<TAG>` | Notes |
| --- | --- | --- |
| `ENABLE_DYNAMIC_CREDENTIALS_VAULT` | `ENABLE_DYNAMIC_CREDENTIALS_VAULT_<TAG>` | Enables the configuration. |
| `VAULT_ADDR` | `VAULT_ADDR_<TAG>` | Required. |
| `VAULT_NAMESPACE` | `VAULT_NAMESPACE_<TAG>` | Optional, sent as `X-Vault-Namespace` when not blank. |
| `WORKLOAD_IDENTITY_VAULT_AUTH_PATH` | `WORKLOAD_IDENTITY_VAULT_AUTH_PATH_<TAG>` | Optional, defaults to `jwt` (also when blank). |
| `WORKLOAD_IDENTITY_VAULT_ROLE` | `WORKLOAD_IDENTITY_VAULT_ROLE_<TAG>` | Required. |
| `WORKLOAD_IDENTITY_VAULT_ROLE_PLAN` | `WORKLOAD_IDENTITY_VAULT_ROLE_<TAG>_PLAN` | Optional role for plan-phase steps, see [run phase](#separating-plan-and-apply-identities-run_phase). |
| `WORKLOAD_IDENTITY_VAULT_AUDIENCE` | `WORKLOAD_IDENTITY_VAULT_AUDIENCE_<TAG>` | Audience of the JWT sent to this Vault. Required for a tag. |
| `VAULT_TOKEN` (output) | `VAULT_TOKEN_<TAG>` and `TF_VAR_terrakube_vault_token_<tag>` (output) | `<tag>` is the tag in lower case. |

- A tag is 1 to 32 upper-case letters, digits and `_`, starting with a letter or digit. `PLAN` and tags ending in `_PLAN` are refused, since they would read as the plan variant of another setting.
- A workspace can have at most 10 tagged configurations.
- A tagged configuration does not fall back to the default settings (except the `jwt` auth path): set its address, role and audience even when they match the default ones. It works without the default configuration.
- Each configuration gets its own JWT, with its own audience and the same subject, claims and `terrakube_run_phase` as the default one. Give each Vault server or auth mount a distinct audience (and bind it in `bound_audiences`), so that a JWT issued for one cannot be used to log in to another.
- Every configuration is checked before the first JWT is signed and the first login. If a setting is missing, `VAULT_ADDR` is not an `http` or `https` URL with a host and no query, the address and auth path do not form a valid URL (percent-encode special characters), a tag is invalid or any login fails, the job fails before it is dispatched, and the error names the tag, for example `Vault dynamic credentials [SHARED]: VAULT_ADDR_SHARED is not set`.
- All the logins of a step share one deadline, `DynamicCredentialVaultTotalDeadlineSeconds` (`io.terrakube.dynamic.credentials.vault.total-deadline-seconds`, default `40`), in addition to the per-login `DynamicCredentialVaultDeadlineSeconds` (default `20`).
- A workspace that already has a variable whose name starts with `ENABLE_DYNAMIC_CREDENTIALS_VAULT_` now gets a Vault login for it, or a failed job when that configuration is incomplete or its tag is invalid. Rename or remove such variables before upgrading if they are not meant as Vault configurations.

For example, to read from a `shared` namespace in addition to the default configuration:

```shell
ENABLE_DYNAMIC_CREDENTIALS_VAULT=1
WORKLOAD_IDENTITY_VAULT_AUDIENCE=vault.workload.identity
VAULT_ADDR=http://localhost:8200
WORKLOAD_IDENTITY_VAULT_ROLE=tfc-role

ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED=1
WORKLOAD_IDENTITY_VAULT_AUDIENCE_SHARED=vault.shared.workload.identity
VAULT_ADDR_SHARED=https://vault.shared.example.com
VAULT_NAMESPACE_SHARED=shared
WORKLOAD_IDENTITY_VAULT_AUTH_PATH_SHARED=terrakube-jwt
WORKLOAD_IDENTITY_VAULT_ROLE_SHARED=tfc-shared-role
WORKLOAD_IDENTITY_VAULT_ROLE_SHARED_PLAN=tfc-shared-read-only-role
```

The default provider reads `VAULT_ADDR`, `VAULT_NAMESPACE` and `VAULT_TOKEN` from the environment. Terraform cannot read `VAULT_TOKEN_SHARED` directly, so the aliased provider takes its token from the `terrakube_vault_token_shared` input variable, which Terrakube sets through `TF_VAR_terrakube_vault_token_shared`. An aliased provider reads the same environment as the default one, so it must set `address` (and `namespace`, when it uses one) explicitly, or it sends the tagged token to `VAULT_ADDR`/`VAULT_NAMESPACE`.

Declare the variable `ephemeral`, which needs Terraform 1.10 or later, or OpenTofu 1.11 or later:

> [!WARNING]
> Without `ephemeral = true` the token is stored in the saved plan and in its JSON rendering (which Terrakube keeps in storage and gives to policy checks as input), even when the variable is `sensitive`. Terrakube applies the saved plan, so the apply step would reuse the plan step's token instead of its own: it would apply with the read-only `WORKLOAD_IDENTITY_VAULT_ROLE_<TAG>_PLAN` role, and fail once the token's TTL has run out, for example while the run waits for approval.

```terraform
variable "terrakube_vault_token_shared" {
  type      = string
  sensitive = true
  ephemeral = true
}

provider "vault" {
  skip_child_token = true
}

provider "vault" {
  alias            = "shared"
  address          = "https://vault.shared.example.com"
  namespace        = "shared"
  token            = var.terrakube_vault_token_shared
  skip_child_token = true
}

data "vault_kv_secret_v2" "password" {
  mount = "shared"
  name  = "kv/creds"
}

data "vault_kv_secret_v2" "shared_password" {
  provider = vault.shared
  mount    = "kv"
  name     = "creds"
}
```
