# Execution settings

Execution mode and agent pool are resolved independently from organization to project to workspace.
An organization sets its default mode and can select a default agent pool. A project can use that mode
or override it with local or remote execution, and can independently inherit or override the pool.
A workspace can inherit each setting from its project or choose its own value. A workspace without a
project inherits from its organization when inheritance is selected. An explicit default-executor pool
is different from inheriting a pool.

In workspace settings, selecting the project or organization default execution mode hides the pool
selector and resets the workspace pool to inherit when saved. Existing workspaces that already inherit
the mode but override the pool retain that override; the UI warns about it until the mode is switched
to a custom value and back to the default. API clients can still configure the two settings independently.

In project settings, Agent (custom) offers the default executor and the organization's agent pools.
Selecting Agent (custom) initially selects the default executor. Existing projects with an inherited pool
or default executor retain that setting until changed. A pool override remains configured when another
mode is selected, and the UI warns about it; select Agent (custom) to change it.
Workspace settings offer the same executor and pool choices and initially select the default executor
when switching to Agent (custom). Existing workspace settings are preserved until changed.

Local mode tells the Terraform CLI to perform plans and applies on the user's machine. Remote mode
uses Terrakube execution. A selected pool routes remote jobs to its persistent executor, even when
ephemeral execution is enabled; without a selected pool, the existing executor configuration applies.

Existing workspaces retain their explicit mode and agent when upgrading. Existing API clients that
do not set `inheritExecutionMode` or `inheritAgent` continue to create workspaces with explicit
settings. New workspaces created in the UI inherit the pool; the UI preserves the local default of
CLI-driven workspaces unless the selected project supplies a mode.

Changing an effective mode is rejected while an affected workspace has an active run. Wait for those
runs to finish before changing the setting. Changing a pool does not itself change execution mode.
An agent pool used as an organization or project default cannot be deleted until it is unassigned.
Agent pools belong to their organization and cannot be moved between organizations.
To migrate a workspace to another organization, first remove any project or agent pool belonging
to the source organization. Use the workspace migration endpoint, which requires management rights
on the source workspace and target organization. Direct organization relationship changes through
the Elide API are restricted to platform superusers. A project with attached workspaces cannot be
moved between organizations.
