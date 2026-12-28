# Execution settings

Execution mode and agent pool are resolved independently from organization to project to workspace.
An organization sets its default mode and can select a default agent pool. A project can use that mode
or override it with local or remote execution, and can independently inherit or override the pool.
A workspace can inherit each setting from its project or choose its own value. A workspace without a
project inherits from its organization when inheritance is selected. An explicit default-executor pool
is different from inheriting a pool.

Only organization admin teams and platform superusers can change the organization default mode or pool.
Workspace-management permissions alone do not grant access to organization-wide execution settings.

In workspace settings, selecting the project or organization default execution mode hides the pool
selector and resets the workspace pool to inherit when saved. Existing workspaces that already inherit
the mode but override the pool retain that override; the UI warns about it until the mode is switched
to a custom value and back to the default. If another mode is selected before saving, the previous pool
selection is restored. API clients can still configure the two settings independently.

In project settings, Agent (custom) offers the default executor and the organization's agent pools.
Existing projects with an inherited pool or default executor retain that setting until changed.
Selecting Organization default resets the project pool to inherit when saved. If another mode is selected
before saving, the previous pool selection is restored. Existing projects that already inherit the mode
but override the pool retain that override; the UI warns about it until the mode is switched to a custom
value and back to the default. A pool override remains configured when Local (custom) is selected.
Workspace settings offer the same executor and pool choices. Switching to Agent (custom) selects the
default executor when the pool was inherited; an existing custom pool remains selected.

Local mode tells the Terraform CLI to perform plans and applies on the user's machine. Remote mode
uses Terrakube execution. A selected pool routes remote jobs to its persistent executor, even when
ephemeral execution is enabled; without a selected pool, the existing executor configuration applies.

Existing workspaces retain their explicit mode and agent when upgrading. Existing API clients that
do not set `inheritExecutionMode` or `inheritAgent` continue to create workspaces with explicit
settings. New workspaces created in the UI inherit the pool; the UI preserves the local default of
CLI-driven workspaces unless the selected project supplies a mode.

## Variable collection ties on upgrade to 2.35

For each category and key, Terrakube checks collections attached to the workspace, then the
project, then the organization. Within a scope, higher priority wins. If priorities tie, the
lowest collection ID wins, comparing lowercase UUIDs as text. The previous result could vary
with the order of the database rows. Explicit workspace values still take precedence.

Before upgrading, check for duplicate keys in the same category, scope and priority. Use
distinct priorities where the choice matters. For example, if two collections supply
`TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR`, the selected value can change where jobs run when
there is no effective agent pool and the job uses collection defaults. Check the source of
the effective variable and run a plan in staging. Recreating a collection gives it a new ID.

## Upgrade note: existing workspace agent assignments

After upgrading, an existing workspace with an explicitly assigned agent pool routes remote jobs to
that pool's persistent executor, even if `TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR` is enabled. Before
this change, the ephemeral-executor flag took precedence over the workspace's stored agent
assignment. This can change the executor URL, network access, and credentials used by runs from
those workspaces.

To keep using ephemeral execution for a workspace, ensure it has no effective agent pool assigned
at the workspace, project, or organization level, and keep `TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR`
enabled. If a selected pool is desired, the persistent executor for that pool takes precedence.

Changing an effective mode or agent pool is rejected while an affected workspace has an active run.
This includes moving a workspace between projects, or out of a project, when it would change its
inherited pool. Wait for those runs to finish before changing either setting. Changing a pool does not
itself change execution mode.
Default-project migrations defer affected workspaces and retry with exponential backoff from 30 seconds
to a maximum of 15 minutes until their active runs finish. Retries only revisit deferred workspaces
that still have their original project; later project assignments and changes to the organization
default take precedence when the retry runs.
Migration recovery schedules each organization and target project separately, so a stale retry for an
older default cannot block the current default. Retries also pick up pending work if a default changes back.
Migrated workspaces receive the default project's missing tags; existing tag values are preserved.
To create a workspace without a project when an organization has a default, use JSON:API with
`"project": {"data": null}` in `relationships`. Elide GraphQL does not support `project: null` in
workspace creation inputs; omitting `project` instead selects the organization's default.
An organization's default project cannot be deleted or moved to another organization until the
default is cleared or changed to another project.
An agent pool used as an organization or project default cannot be deleted until it is unassigned.
Agent pools belong to their organization and cannot be moved between organizations.
To migrate a workspace to another organization, first remove any project or explicitly selected agent
pool belonging to the source organization. Use the workspace migration endpoint, which requires management rights
on the source workspace and target organization. Direct organization relationship changes through
the Elide API are rejected; the migration endpoint atomically moves the workspace's jobs and history
as well. A project with attached workspaces cannot be moved between organizations.
When the workspace inherits its pool, migration clears any dormant workspace pool belonging to a
different organization. Older migrated workspaces can retain such a dormant reference; it cannot be
activated as a custom pool, but it does not prevent other relationship changes.
The migration endpoint returns HTTP 409 when an active run blocks an effective execution-mode or
agent-pool change; wait for the run to finish and retry.
