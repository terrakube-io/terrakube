# Publish a module preview

A preview is a private ZIP of the module folder at one reviewed commit.
Use it to test a change in the publishing organization before creating a
release tag. A branch push or [tag refresh](module-version-refresh.md)
cannot publish or replace it.

## Before publishing

Upgrade the API and registry together. Both need access to the same registry
storage. The API checks for and writes objects under `module-previews/` and
the registry reads them. Keep the bucket private and back up these objects
with the database. Complete the rollout before creating previews.

Use an interactive sign-in with permission to manage modules in the owning
organization. Personal and service tokens cannot publish a preview. Use an
HTTPS source without embedded credentials or an SSH source with its deploy
key configured in Terrakube.

Review the saved repository, module folder and full commit ID. Check all tracked
files in that folder for sensitive material. The publisher rejects Terraform
working directories, state files, CLI credentials, symbolic links and Git
submodules. It cannot detect every committed secret. A preview allows up to
4,096 files and a 32 MiB ZIP. The API fetches a shallow copy of the entire
commit before it selects the module folder. Size the API pod's temporary
storage for two concurrent fetches, especially for large repositories.

## Publish and install

Keep the final version, including the label and commit suffix, within
64 characters. Send an authenticated JSON request to
`POST /module/v1/organization/{orgId}/module/{moduleId}/preview` on the API.

```json
{
  "branch": "feature/network",
  "commit": "0123456789abcdef0123456789abcdef01234567",
  "baseVersion": "1.4.0",
  "label": "pr42"
}
```

Supply the branch name without `refs/heads/` and the full lowercase commit ID.
The server verifies the branch head at fetch time and returns the version,
commit, branch and archive SHA-256. Pin the exact version in the consuming
configuration.

```hcl
module "network" {
  source  = "registry.example.org/platform/network/aws"
  version = "= 1.4.0-preview.pr42.g0123456789ab"
}
```

## Retries and retirement

A new publication returns 201. Retrying the same request while the branch
still points at that commit returns 200. A moved branch or conflicting version
returns 409. Review the new commit before publishing another version. A 429
response includes `Retry-After`.

Use the module version status to deprecate, remove or restore a preview.
Removing it reserves the version. A module with any preview, including a
removed one, stays with the publishing organization. Restore a missing
archive from backup. Never substitute a current branch checkout.

A failed publication or permanent module deletion can leave an unreferenced
archive. Record the organization and module IDs before deleting a module.
Reconcile `module-previews/<organization ID>/<module ID>/` with the database
during a maintenance window while publication is stopped. Retain any digest
needed by another preview, a removed version or a restorable backup.

## Rolling back

Complete the stable version update and upgrade every API and registry replica
before publishing. Older API pollers can delete a preview because it has no Git
tag. If previews exist, keep the updated services running and fix forward. If
a downgrade is unavoidable, stop writes and restore the matching database and
storage backups from before publication. Reconcile later changes before
resuming writes.
