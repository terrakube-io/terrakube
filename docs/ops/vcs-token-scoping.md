# VCS token scoping and executor credentials

This page explains how Terrakube scopes GitHub App installation tokens for job execution, what `$accessToken` contains during runs, and the operator settings available after the GHSA-fxjf-772v-rcc7 security fix.

## GitHub App token scoping and caching

When a step dispatches with a GitHub App connection (`VcsType.GITHUB` with `VcsConnectionType.STANDALONE` and no stored OAuth/PAT token — covering both GitHub.com and GitHub Enterprise Server Apps), the API requests an ephemeral installation token with read-only repository contents permission:

```json
{
  "repositories": ["<repo>"],
  "permissions": {
    "contents": "read"
  }
}
```

The token cannot push commits, modify pull requests, write commit statuses, or manage webhooks.

To avoid requesting a new token on every step dispatch, policy lookup, and extension lookup, the API caches these read-only tokens in Redis across all API replicas, encrypted with `InternalSecret` (AES-256-GCM). Cache entries are keyed by VCS ID, installation ID, owner, and repository (preventing cross-organization sharing) and expire 10 minutes before GitHub's `expires_at` timestamp, so no per-job revocation is needed.

The `terrakube-registry` service runs trusted server-side module/provider discovery and continues using the organization-level `github_app_token` table unchanged.

## `$accessToken` and extension tokens during execution

By default:

- The executor clears `accessToken` on the job immediately after `SetupWorkspace` clones the workspace repository. Terraform/OpenTofu (`init`, `plan`, `apply`, `destroy`, `show`), `data "external"` programs, and Bash/Groovy template scripts do not receive `$accessToken`.
- `TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN` is attached by the API only for steps that declare `commands` or `onFailure` scripts, is stripped from every Terraform/OpenTofu (`init`, `plan`, `apply`, `destroy`, `show`), Bash, Groovy, and OPA subprocess via `InfracostEnvSanitizer`, and is removed from the job in `finally`.

Templates that previously relied on `$accessToken` to push commits, post PR comments, update commit statuses, or access other repositories must configure a dedicated credential.

## Operator settings

| Spring property | Environment variable | Default | Purpose |
| --- | --- | --- | --- |
| `io.terrakube.executor.expose-vcs-token-to-scripts` | `ExecutorExposeVcsTokenToScripts` | `false` | Expose the read-only, single-repository GitHub App token as `$accessToken` to Bash/Groovy template scripts. |
| `io.terrakube.vcs.github.scope-to-single-repo` | `VcsGithubScopeToSingleRepo` | `true` | Restrict GitHub App job, policy, and extension tokens to the single repository being cloned. |

### `ExecutorExposeVcsTokenToScripts`

Set `io.terrakube.executor.expose-vcs-token-to-scripts=true` (or `ExecutorExposeVcsTokenToScripts=true`) on the API service if existing Bash or Groovy template scripts need `$accessToken` for read-only access to the workspace's own repository.

This setting is ignored unless all of the following hold:

- `io.terrakube.vcs.github.scope-to-single-repo` is `true` (so `$accessToken` is never an installation-wide token).
- The workspace uses a GitHub App connection (`VcsType.GITHUB`, `VcsConnectionType.STANDALONE`, and no stored `accessToken` — which applies to both GitHub.com and GitHub Enterprise Server Apps).
- The workspace does not use SSH (`SSH` private keys are never exposed as `$accessToken`).

Workspace-level environment variables cannot enable this behaviour.

### `VcsGithubScopeToSingleRepo` and private Git submodules

Workspace repository clones run with submodule cloning enabled (`setCloneSubmodules(true)`), and JGit reuses the workspace credentials for submodules. Because GitHub App job tokens are scoped to the workspace repository by default, cloning private Git submodules hosted in **other** repositories of the same installation fails.

To handle private submodules in other repositories, choose one of:

1. **Recommended:** Use an SSH deploy/module key on the workspace, or publish shared modules through the Terrakube Private Registry (`terrakube-registry` is unaffected by single-repo job scoping).
2. **Compatibility escape hatch:** Set `io.terrakube.vcs.github.scope-to-single-repo=false` (`VcsGithubScopeToSingleRepo=false`) on the API service. This omits `"repositories"` from the GitHub App token request while keeping `permissions: {"contents": "read"}` only (no write, webhook, PR, or status permissions).

> [!WARNING]
> Setting `io.terrakube.vcs.github.scope-to-single-repo=false` allows a workspace with a `.gitmodules` file to clone any other repository in the same GitHub App installation during `git clone`. When `scope-to-single-repo=false`, `ExecutorExposeVcsTokenToScripts` is also disabled automatically so scripts never receive an installation-wide token.

## Non-GitHub-App VCS connections

OAuth, personal access token (PAT), GitLab, Bitbucket, and Azure DevOps connections do not receive repository-scoped tokens from the provider in this change. However, the executor still clears `accessToken` immediately after cloning the workspace repository, never passes `$accessToken` to Terraform/OpenTofu or scripts, and strips `TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN` from all subprocesses.
