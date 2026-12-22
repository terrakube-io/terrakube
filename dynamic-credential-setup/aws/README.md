# Setup Terrakube Dynamic Credentials (AWS)

## Requirements

### Signing keys

By default the API uses [mounted PEM keys](https://docs.terrakube.io/user-guide/workspaces/dynamic-provider-credentials#generate-public-and-private-key). The private key must be PKCS#8.

To keep the private key in AWS KMS instead, create an [asymmetric RSA signing key](https://docs.aws.amazon.com/kms/latest/developerguide/symm-asymm-choose-key-spec.html) with key usage `SIGN_VERIFY`, then set these environment variables on the **API** container:

```sh
DynamicCredentialSigningProvider=aws-kms
DynamicCredentialKmsKeyArn=arn:aws:kms:us-east-1:123456789012:key/12345678-1234-1234-1234-123456789012
DynamicCredentialId=workload-2026-12
```

Use the key ARN, not an alias. The API uses the AWS SDK default credential chain and the region in the ARN. Give only the API's AWS identity `kms:Sign` and `kms:GetPublicKey` on this key, with corresponding access in the key policy. Executors do not need these permissions; no PEM files are needed in KMS mode. The API still issues RS512 workload identity tokens for all configured providers (`DynamicCredentialAlgorithm` must stay `RS512`), and publishes the matching KMS public key in JWKS.

All API replicas must use the same key and `DynamicCredentialId` (the JWT key ID). Only one key is published at a time. For a cutover from PEM or a KMS key replacement, use a new key ID and coordinate the rollout with in-flight token expiry and verifier JWKS caches.

### KMS availability and failure handling

- After `ApplicationReadyEvent`, a best-effort background task loads and validates
  the KMS public key. It does not delay readiness or fail startup, and logs lookup
  failures. JWKS or signing can also initiate a lookup if the key is not loaded.
  Successful results are cached for the lifetime of the signer. Failed lookups
  are cached for 10 seconds, including access-denied and throttling responses.
- Only one key lookup runs at a time. Signing and JWKS wait up to 3 seconds for
  an in-flight lookup and reuse its result. Interrupted or timed-out signing
  waits remain retryable. Transient failures return HTTP 503 with `Retry-After: 10`.
  Permanent failures, such as access denied or invalid keys, return HTTP 500
  without a retry header. Both responses use `Cache-Control: no-store`; no failed
  response or empty KMS key set is cached by the controller. Lookup failures
  are logged without raw SDK messages or key material, once per actual KMS
  lookup rather than per cached retry. Timed-out or interrupted waiters do not
  emit additional log messages.
- Warm-up validates `kms:GetPublicKey` access and RS512 compatibility; it does
  not exercise `kms:Sign`, whose permission is checked when issuing a token.
- Missing `kms:GetPublicKey` permission, unsupported keys, or an unavailable KMS
  service affect JWKS and dynamic-credential jobs, while the rest of the API
  remains available. Key loading retries after the failure cache expires, so
  recovery does not require an API restart.
- KMS calls have a 10-second total timeout, including SDK retries, and a 3-second
  timeout per attempt.
- Key lookup and signing failures caused by throttling, service 5xx responses, network I/O, or
  SDK call timeouts use the existing bounded dispatch retry policy. The executor
  is not submitted until credentials have been generated successfully. Access
  denial, invalid keys, and missing AWS credentials fail dispatch immediately.
- Retry errors include the KMS error code and HTTP status without service messages
  or request/response bodies.
- An unset or blank `DynamicCredentialSigningProvider` selects PEM. Unknown
  values stop startup with an error listing `pem` and `aws-kms` as supported values.

### Upgrading existing installations

When dynamic credentials are enabled, a missing or invalid private PEM signing key now
fails job dispatch. Previously, Azure, AWS, and GCP jobs could proceed with an empty
token when no key was configured. This change intentionally prevents execution
without the requested workload identity.

Before upgrading, either configure valid public and PKCS#8 private PEM keys, select
and configure AWS KMS signing, or disable dynamic credentials for workspaces that
do not use them. Valid PEM configurations retain the same RS512 token format.

The `ENABLE_DYNAMIC_CREDENTIALS_AZURE`, `ENABLE_DYNAMIC_CREDENTIALS_AWS`,
`ENABLE_DYNAMIC_CREDENTIALS_GCP`, and `ENABLE_DYNAMIC_CREDENTIALS_VAULT` environment
variables retain presence-based opt-in, except that an explicit `false` now
turns credentials off (case-insensitive, with surrounding whitespace ignored).
Legacy values such as `1`, empty strings, and other non-`false` values remain
enabled; these jobs must still obtain credentials before dispatch. Use `true`
for new configurations. Upgrade the API and executor together so both honor
explicitly disabled AWS/GCP flags and preserve existing credential file paths.

PEM JWKS discovery retains HTTP 200 with an empty key set when the public-key
file is missing or unreadable. Malformed key data remains an error; missing or
invalid private keys still prevent credential issuance.

PEM public-key read and parse failures are cached for 10 seconds. Concurrent
requests share the failure and its single log entry; after the cache expires,
the next lookup can read a repaired key. Parser errors never log key material.

### Workload identity setup

Validate the following endpoints are working:

- https://terrakube-api.mydomain.com/.well-known/jwks
- https://terrakube-api.mydomain.com/.well-known/openid-configuration

Set terraform variables using: ***"variables.auto.tfvars"***

```terraform
terrakube_token = "TERRAKUBE_PERSONAL_ACCESS_TOKEN"
terrakube_api_hostname = "TERRAKUBE-API.MYCLUSTER.COM"
terrakube_federated_credentials_audience="aws.workload.identity"
terrakube_organization_name="simple"
terrakube_workspace_name = "dynamic-workspace-aws"
aws_region = "us-east-1"
```

> To generate the API token check [here](https://docs.terrakube.io/user-guide/organizations/api-tokens)

Run Terraform apply to create the federated credential setup in AWS and a sample workspace in terrakube for testing

To test the following terraform code can be used:


```terraform
terraform {

  cloud {
    organization = "terrakube_organization_name"
    hostname = "terrakube-api.mydomain.com"

    workspaces {
      name = "terrakube_workspace_name"
    }
  }
}

provider "aws" {


}

# The role created by this setup is scoped by the terrakube:workspace session tag,
# so it can only access the prefix that matches the workspace name.
# The bucket "my-terrakube-bucket" is expected to already exist.
resource "aws_s3_object" "example" {
  bucket  = "my-terrakube-bucket"
  key     = "dynamic-workspace-aws/example.txt"
  content = "hello from terrakube dynamic credentials"
}
```

## Session tags (ABAC)

The AWS web identity token issued by Terrakube can also carry AWS session tags. This lets you scope IAM roles with `aws:PrincipalTag` (attribute-based access control) instead of creating one role per workspace.

Session tags are opt-in. They are only added when the workspace sets the `ENABLE_AWS_SESSION_TAGS` environment variable to `true`. This is required because emitting session tags needs `sts:TagSession` in the role trust policy; without it `AssumeRoleWithWebIdentity` fails. Leaving the variable unset keeps the token unchanged, so existing workspaces are not affected. Each tag value must be the name itself, so Terrakube never rewrites a name to fit: rewriting would let `prod#eu` and `prod,eu` share the tag `prod_eu`. An organization, workspace or project name gets a tagged token only if it is 1 to 256 characters of letters, digits, spaces and `_ . / = + @ -`, and not only spaces; otherwise Terrakube issues no token. AWS also allows `:` in tag values, but a name containing `:` never gets dynamic credentials, because `:` separates the parts of the token subject.

The following tags are sent as transitive principal tags:

- `terrakube:org` - organization name
- `terrakube:workspace` - workspace name
- `terrakube:project` - project name (only when the workspace belongs to a project)
- `terrakube:run_phase` - `"plan"` or `"apply"` (when the instance enables run phases and the workspace sets `ENABLE_DYNAMIC_CREDENTIALS_RUN_PHASE=true` or enables the provider with `TFC_AWS_PROVIDER_AUTH=true` or `TFC_AWS_PROVIDER_AUTH_<tag>=true`)

Two things are required in the role trust policy:

- The `sts:TagSession` action must be allowed, otherwise the assume call fails.
- A `ForAllValues:StringEquals` condition on `aws:TagKeys` restricts which tag keys are accepted. This prevents Terrakube from setting any tag key other than the ones listed. The `main.tf` in this folder already applies this guardrail:

The `main.tf` in this folder trusts only the subject of its own workspace:

```json
"Action": [
  "sts:AssumeRoleWithWebIdentity",
  "sts:TagSession"
],
"Condition": {
  "StringEquals": {
    "terrakube-api.mydomain.com:aud": "aws.workload.identity",
    "terrakube-api.mydomain.com:sub": "organization:my-org:workspace:my-workspace"
  },
  "ForAllValues:StringEquals": {
    "aws:TagKeys": [
      "terrakube:org",
      "terrakube:workspace",
      "terrakube:project",
      "terrakube:run_phase"
    ]
  }
}
```

Once the tags are set, you can reference them in permission policies. For example, this policy (used in `main.tf`) allows access only to the S3 prefix that matches the caller workspace:

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Action": "s3:*",
      "Resource": "arn:aws:s3:::my-terrakube-bucket/${aws:PrincipalTag/terrakube:workspace}/*"
    }
  ]
}
```

The subject joins names with `:`, so Terrakube issues no credentials when an organization or workspace name contains `:`. The same applies to a project name when the project is part of the subject. Otherwise a workspace named `prod:run_phase:apply` would get the subject of the `prod` workspace's apply phase. Such a job fails with an error that names the field to rename.

To share one role across every workspace of an organization, you can relax the subject to `"StringLike": { "...:sub": "organization:my-org:workspace:*" }`. Then any workspace in the organization, including one created later, can assume the role, and only the `terrakube:workspace` tag in the permission policy separates them. Use it only when every policy attached to the role is scoped by that tag.

You can also restrict the accepted tag values (not only the keys) with `aws:RequestTag/<key>` in the trust policy if you want to pin a role to a specific organization or workspace.

## Separating Plan and Apply Identities (`run_phase`)

You can give plan steps a read-only IAM role while reserving write permissions for apply and destroy steps:

1. Ensure the instance-level kill switch `DynamicCredentialRunPhaseEnabled` (`io.terrakube.dynamic.credentials.run-phase.enabled`) is `true` (its default).
2. On the workspace, set:
   - `ENABLE_DYNAMIC_CREDENTIALS_RUN_PHASE=true` — when set strictly to `"true"` (case-insensitive; other values such as `no` or `off` leave it disabled), appends `:run_phase:<phase>` (`:run_phase:plan` or `:run_phase:apply`) to the JWT `sub` claim and adds `terrakube:run_phase` to AWS session tags (when `ENABLE_AWS_SESSION_TAGS=true`).
   - `WORKLOAD_IDENTITY_ROLE_AWS_PLAN` — the read-only IAM role ARN used for `plan` steps (falls back to `WORKLOAD_IDENTITY_ROLE_AWS` when unset).
3. Enforce the phase in your AWS IAM trust policies (without this, a plan step token could still assume the apply role if the apply role accepts both phases):
   - **Plan role trust condition**: `"StringEquals": { "<host>:sub": "organization:<org>:workspace:<ws>:run_phase:plan" }` (or `"aws:RequestTag/terrakube:run_phase": "plan"` with `ENABLE_AWS_SESSION_TAGS=true`).
   - **Apply role trust condition**: `"StringEquals": { "<host>:sub": "organization:<org>:workspace:<ws>:run_phase:apply" }` (or `"aws:RequestTag/terrakube:run_phase": "apply"` with `ENABLE_AWS_SESSION_TAGS=true`).

Terrakube also injects `TERRAKUBE_RUN_PHASE` and `TF_VAR_terrakube_run_phase` (`"plan"` or `"apply"`) into every step of a workspace with dynamic credentials enabled. `terraformApply`, `terraformDestroy`, and `customScripts` steps that follow an apply or destroy step in the same flow receive `"apply"`; `terraformPlan`, `terraformPlanDestroy`, `policyEvaluation`, and pre-apply or standalone `customScripts` steps receive `"plan"`. Note that `TeamPlanJob` still allows users with plan-only rights to queue templates that include an apply step without approval; the separation protects plan steps of admin-controlled templates, and enforcement relies on the IAM trust policy.

### Multiple AWS providers in one workspace

Terrakube writes one AWS shared config file per enabled tag. The tag suffix in each workspace environment variable is the exact key in `var.tfc_aws_dynamic_credentials.aliases`. In this example, `hub` uses separate plan and apply roles, and `central_dev` uses one role for both phases.

```dotenv
TFC_AWS_PROVIDER_AUTH_hub=true
TFC_AWS_PLAN_ROLE_ARN_hub=arn:aws:iam::111111111111:role/terraform-plan
TFC_AWS_APPLY_ROLE_ARN_hub=arn:aws:iam::111111111111:role/terraform-apply
TFC_AWS_PROVIDER_AUTH_central_dev=true
TFC_AWS_RUN_ROLE_ARN_central_dev=arn:aws:iam::222222222222:role/terraform
```

Declare the workspace input and select a file for each provider. Regional providers for the same account can share a tag:

```hcl
variable "tfc_aws_dynamic_credentials" {
  type = object({
    default = object({ shared_config_file = string })
    aliases = map(object({ shared_config_file = string }))
  })
}

provider "aws" {
  alias               = "hub"
  region              = "us-east-1"
  shared_config_files = [var.tfc_aws_dynamic_credentials.aliases["hub"].shared_config_file]
  allowed_account_ids = ["111111111111"]
}

provider "aws" {
  alias               = "hub_west"
  region              = "us-west-2"
  shared_config_files = [var.tfc_aws_dynamic_credentials.aliases["hub"].shared_config_file]
  allowed_account_ids = ["111111111111"]
}

provider "aws" {
  alias               = "central_dev"
  region              = "us-east-2"
  shared_config_files = [var.tfc_aws_dynamic_credentials.aliases["central_dev"].shared_config_file]
  allowed_account_ids = ["222222222222"]
}
```

An alias-only workspace needs only tagged auth flags. To configure a default provider as well, set `TFC_AWS_PROVIDER_AUTH=true`, configure its untagged role variables, and use `var.tfc_aws_dynamic_credentials.default.shared_config_file`. When both untagged flags are enabled, `TFC_AWS_PROVIDER_AUTH=true` selects the default identity and takes precedence over `ENABLE_DYNAMIC_CREDENTIALS_AWS=true`. An existing Terrakube workspace can keep its native AWS role and audience settings for the default entry while adding tagged aliases. The executor points the unaliased provider at the default config file, so its existing provider block continues to work. Each aliased provider selects its own file. For these runs Terraform and Bash/Groovy hooks (including custom scripts) use the generated AWS config and ignore ambient AWS credentials, profiles, and instance metadata.

Auth flags accept `true` and `false` case-insensitively with optional surrounding whitespace. Tags are 1–128 ASCII letters, digits, or underscores and retain their case. The uppercase tag `TYPE` is reserved.

Terrakube resolves each setting from its tag-specific variable, then from the corresponding `TFC_DEFAULT_AWS_*` variable. For each enabled tag it selects the current phase's role, falling back to the run role. When the instance disables run phases, it uses the run role. An enabled configuration with no matching role stops dispatch. To override the default audience of `aws.workload.identity`, set `TFC_AWS_WORKLOAD_IDENTITY_AUDIENCE_<tag>` for one configuration or `TFC_DEFAULT_AWS_WORKLOAD_IDENTITY_AUDIENCE` for all of them.

Use the Terrakube OIDC issuer in each AWS account. Pin each role's trust policy to its configured audience and the workspace and phase as described above. Tagged configurations enable the phase suffix automatically when the instance enables run phases. For project-only subjects, use the workspace and phase request tags with `ENABLE_AWS_SESSION_TAGS=true`. Deploy the API and executor changes together.

For example, with run phases enabled on the instance and workspace subjects, the same workspace can issue these OIDC subjects:

| Configuration | Plan subject | Apply subject |
| --- | --- | --- |
| Native default with the phase suffix disabled | `organization:example:workspace:network` | `organization:example:workspace:network` |
| Tagged AWS provider | `organization:example:workspace:network:run_phase:plan` | `organization:example:workspace:network:run_phase:apply` |

Set `ENABLE_DYNAMIC_CREDENTIALS_RUN_PHASE=true` to include the phase suffix for the native default as well.
