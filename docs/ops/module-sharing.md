# Share a module with another organisation

Modules are private on upgrade. A grant lets one named organisation on the same
Terrakube installation install the stable versions of one module. It covers
existing and future releases, including deprecated versions. Removed versions,
prereleases and branch previews stay out of the shared list.

Check the contents of the module folder at each published tag before sharing.
Everyone who can use the consuming organisation's registry can obtain a copy of
those files. A grant does not give the consumer access to the publisher's API,
other modules, providers, repository credentials or workspaces.

## Upgrade and recovery

Back up the database and registry storage together before enabling sharing.
Before upgrading the registry, check its access to `module-sharing/` and
`shared-modules/`. A cold lookup can check for a marker even on a private
module with no grants. Confirm the registry can distinguish a missing marker
from an access error, then try a private install on a cold replica.

On [Amazon S3](https://docs.aws.amazon.com/AmazonS3/latest/API/API_HeadObject.html),
check `HeadObject` with the registry role. It needs `s3:GetObject` for the
marker. A missing object should return 404. Without `s3:ListBucket` it can
return 403, which stops the install. Check bucket and prefix permissions
before rollout. Keep the bucket private.

Deploy the module grant reader in #4321 on every registry replica before adding a
grant. Until then, grants can be listed and revoked by the publisher but do not
let the recipient install modules. Finish the rollout on every API replica too.
Older API versions cannot enforce the source restrictions on shared modules.
Once grants exist, keep the updated services in place and fix forward. If a
downgrade is unavoidable, stop writes and restore the matching database and
storage backups from before sharing was enabled. Reconcile later changes
before resuming writes.

## Grant access

Ask the consumer for its organisation ID and confirm it with the intended recipient.
Use the UUID, even when both teams recognise the organisation by name.

Refresh the module first. Check that the registry can still fetch each
stable tag in use, including deprecated pins. The recorded tag must match
the current prefix and version, with or without a leading `v` on the version.
Check the full 40-character commit ID. Once shared, the publisher also needs
the verified archive. An old ZIP stored by name alone is no fallback, even
after revocation if the format marker remains.

Use an interactive sign-in with permission to manage the publishing
organisation's modules. A personal or service token cannot grant or revoke
access. List or create grants through this JSON:API collection.

```text
/api/v1/organization/{publisherId}/module/{moduleId}/share
```

Send a `POST` with `Content-Type: application/vnd.api+json`. Replace the example
UUID with the consumer's ID.

```json
{
  "data": {
    "type": "module_share",
    "attributes": {
      "consumerId": "a44ca5a0-ae0c-419b-a86a-737222d7e066"
    }
  }
}
```

Keep the returned `data.id` for revocation. Use `GET` on the same collection to
check the current grants. For large lists, request `sort=id&page[size]=500&page[number]=1`
and increment the page number until a page contains fewer than 500 grants.
Disabled recipients remain listed so the publisher can revoke their grants.

A grant cannot be edited or moved to another module.
Revoke existing grants before changing the module's owner, source, folder or
tag prefix. Review the new contents before sharing again.

## Install from the receiving organisation

Use the publishing organisation in the source address. Sign in to the registry
with an identity that can read the receiving organisation's modules. Choose a
stable release and supply the inputs the module requires.

```hcl
module "network" {
  source  = "registry.example.org/platform/network/aws"
  version = "= 1.3.2"
}
```

Run `terraform init` or `tofu init` in a new working directory. Try the same
configuration with an identity outside both organisations to confirm that the
module stays private. Sharing does not add a copy to the recipient's catalogue.

## Troubleshoot a denied install

Check the grant, the receiving organisation's status and the caller's current
team or workspace access. The registry checks consumer membership when
listing shared releases and issuing a download ticket. For this check it
looks up a team outside the first 500 results by ID in its own organisation.
A group name alone cannot grant access.

If the directory changed during a check, retry once it has settled. The registry
rejects incomplete results. It stops after 100,000 rows per paged relationship,
400 directory queries or nine membership checks per request. If an install still
fails, look for `Unable to confirm shared module access` in the registry log.

## Revoke access

Send a `DELETE` to the collection path followed by `/{grantId}` and check for
`204 No Content`. A new grant has its own identity. Removing a grant cannot
recall source files that were already downloaded. If a user has access through
another organisation or is a member of the publisher, that access still applies.
Treat the download URL as a credential. A shared ticket expires within
60 seconds. Downloading the ZIP checks the grant and release again. Removing
one user from a team can leave their issued ticket usable until it expires.
Revoke the grant to stop new redemptions for the whole organisation. Adding
the grant back does not reactivate tickets from the old grant.

## Storage

Keep registry storage private and back it up with the database. Shared archives
use `shared-modules/` and are bound to the publishing module, release, Git
commit and folder. Preserve the format markers under `module-sharing/` even
after revocation. Removing a marker can let the publisher fall back to a ZIP
cached under an older name. Exclude both prefixes from legacy ZIP cleanup.
