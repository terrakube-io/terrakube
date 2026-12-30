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
Deploy the module grant reader in #4319 on every registry replica before adding a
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

Sign in as a user with permission to manage modules in the publishing
organisation. Use the following JSON:API collection to list or create grants.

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

## Revoke access

Send a `DELETE` to the collection path followed by `/{grantId}` and check for
`204 No Content`. A new grant has its own identity. Removing a grant cannot
recall source files that were already downloaded. If a user has access through
another organisation or is a member of the publisher, that access still applies.
