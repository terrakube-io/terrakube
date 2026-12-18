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

## Require approval before planning

A Terraform plan can run code from a pull request (PR) with workspace credentials.
Use this setting to review the code before Terrakube sends the run or its credentials
to an executor. The setting is off by default.

### Enable plan approval

1. Upgrade all API instances. Wait for active runs to finish. A change to this setting
   cannot revoke credentials that an executor has received.
2. Open **Settings → General** in the workspace.
3. Select **Require approval before planning** and save the settings.

You can also set the workspace JSON:API attribute `requireApproveToPlan` to `true`.
For PRs that only need a plan, use a template that contains only plan steps.
You can keep `restrictApplyToConfiguredBranch` enabled.

### Review a run

Terrakube requests approval for each run. This includes PRs, pushes, manual runs,
scheduled runs, and the `terrakube plan` and `terrakube apply` commands.

1. Open the run in Terrakube. The PR comment shows the workspace and commit SHA.
   It includes a link to the run if you configured the UI URL. If Terrakube cannot
   post the comment, the run still waits for approval.
2. Check the full commit SHA. Review the code and the run template.
3. Approve or reject the request. You need permission to approve runs in the workspace.

**An auto-apply run can apply changes without another prompt.** After approval,
Terrakube starts the template at the first step. Template approvals and policy checks
still apply. If you reject the request, Terrakube skips all steps, including scripts
that run on rejection.

Terrakube records the reviewer and time separately for plan and apply approvals.
The execution timeout starts when you approve the plan. You cannot approve plan
requests in bulk or with the Terraform CLI apply action.

### Commit checks

For a GitHub PR or GitLab merge request, Terrakube checks that the request is open
and that its latest commit matches the reviewed SHA. It checks again before it sends
each step to an executor. If the request closes or the commit changes, Terrakube
stops the run. Review the new run or request a new plan.

Terrakube also checks pending PR requests at most once every 15 minutes. This check
is separate from the check before each step.

For a manual GitHub run, Terrakube can look up the selected branch's commit before
review. Terrakube retries temporary lookup errors up to the configured dispatch retry
limit. It cannot start the step until the check succeeds.

Supply the full commit SHA for other Git runs. Terrakube blocks remote uploads and
PRs from providers that cannot verify the latest commit.

### Waiting requests and workspace locks

A run that waits for plan approval does not lock the workspace or block the queue.
A PR apply locks the workspace when you approve the plan. A run that waits for a
template approval keeps its place in the queue.

Terrakube groups push, manual, and scheduled requests by template.

- One group contains runs with only plan or destroy-plan steps.
- The other group contains all other runs.

A new request replaces older requests that still need review in the same group.
This applies even if the requests use different branches or the same commit.
For example, a nightly plan leaves a pending plan-and-apply request in place.
Approving a newer PR apply also replaces older requests in the second group.
If you cancel or delete a newer run, start a new run to review an older commit.

### Policy evaluations

Policy evaluations require separate approval. Terrakube uses the saved plan and
commit from the latest completed run, excluding policy evaluations. If the plan
or full commit SHA is missing, the scheduler skips the workspace. A manual request
returns HTTP 400.

A policy evaluation and a Git run can wait for approval at the same time.
The scheduler waits for the evaluation to finish before it starts another one.

### Approve or reject a plan through the API

Read the job and check its full `commitId`. When `planApprovalPending` is `true`,
send a PATCH request to set the job status to `approved` or `rejected`.
Include this header with the job ID and the commit SHA you reviewed.

```http
X-Terrakube-Plan-Decision: <job-id>:<commitId>
```

If the header is missing or the decision no longer matches the request, the API
returns HTTP 409. Reload the job and review the request again. Omit the header
when you approve a later template step.
