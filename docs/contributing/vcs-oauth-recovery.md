# Recovering VCS OAuth connections

GitLab, Bitbucket and Azure DevOps OAuth connections share one renewal path.
GitHub, standalone connections and Azure managed identities keep their existing flows.

## Upgrade to 2.35.0

Plan brief API downtime. Use one API Deployment per database and a shared
clustered JDBC Quartz store. Disable unattended downgrades. A 2.34.x API
cannot load the new Quartz job class.

1. Upgrade the chart and API image together. Confirm the rendered API
   Deployment uses `strategy.type: Recreate`. With the updated chart,
   `api.deploymentStrategy=auto` selects this for `api.version=2.35.0`.
   If using a different deployment method, drain all old API replicas
   before starting the first 2.35.0 replica.
2. Liquibase adds nullable internal columns. Existing authorizations and
   workspace references stay in place. Each API replica checks the same
   Quartz trigger at startup. The first registration starts the global
   job immediately. Joining replicas reuse the persisted schedule.
3. Individual schedules continue at their previous cadence until the
   first successful global scan. A scan must acquire the Redis lease,
   query the database and queue any due work. An empty result counts as
   success. Provider requests finish independently. If the scan fails,
   check Redis and database connectivity. Quartz retries every 15 seconds.
4. Quartz records the first success. New authorizations then use the global
   schedule. On the next successful scan, the API removes default-group
   `ScheduleVcs` jobs prefixed `TerrakubeV2_Vcs_`, including custom callback
   keys. If cleanup stops midway, a later scan retries it.
5. Check the API log for `Completed migration to clustered VCS OAuth recovery`
   and verify the global trigger is running. For future upgrades between
   compatible versions, set `api.deploymentStrategy=RollingUpdate` to avoid
   downtime. Leaving `auto` in place keeps `Recreate` for later versions.

## What happens after an outage

The API registers one Quartz job named `TerrakubeV2_VcsOAuthRecovery` in
the shared JDBC job store. Its first scan is due immediately. Every 15 seconds,
Quartz assigns the scan to an available API replica. Joining replicas reuse the
existing trigger. After an outage, Quartz reschedules a misfired trigger for
immediate execution. The scan checks the current database state.

Quartz prevents overlapping scans for this job. The selected pod dispatches
up to 32 due connections to its pool of four workers. A short Redis lease
protects dispatch. If Redis is unavailable the next scan tries again.
Workers can still be running on another pod when the next scan starts, so
each connection also has a database claim.

Use the same scheduler name, Quartz database and recovery setting on all pods.
After migration the shared sweep renews tokens within five minutes of expiry.
An existing `ERROR` connection with a refresh token is eligible for recovery.

Ordinary VCS requests read stored credentials and never initiate or wait for
renewal. A valid token remains usable during a temporary provider outage.
If the token expires, retry the operation after scheduled renewal succeeds.
The 15-second scan interval does not bound recovery time when the provider
is unavailable or other connections are queued. Explicit OAuth authorization
through VCS settings still exchanges the authorization code immediately.

Each worker claims a connection for 90 seconds in a short transaction, calls
the provider outside the row lock and checks the claim again before saving the
token pair and expiry together. A crash frees the claim after its deadline.
If the provider already invalidated the previous refresh token and the new
one was never committed, the user may have to reconnect.

## Diagnosis

Inspect `terrakube.vcs.oauth.refresh` by provider, trigger and outcome.

- **success** means the API committed the renewal and marked the connection
  `COMPLETED`.
- **retry** preserves credentials. The API stores the next attempt time, with
  exponential backoff and jitter. Provider `Retry-After` values in seconds
  or HTTP date format can extend the delay up to 15 minutes per attempt.
  Check connectivity, rate limits and OAuth app configuration if this persists.
- **reconnect** means the provider returned `invalid_grant`. The API clears
  the unusable credentials and marks the connection `ERROR`. Reauthorize it
  in VCS settings. Existing errors without refresh tokens also need this step.

In organization VCS settings, **Configured** means OAuth setup completed.
The token may have expired since then. A user with **Manage VCS** permission
can choose **Reconnect** if the refresh token is missing. For repeated
`invalid_client` errors, check the OAuth client ID and secret before
reconnecting. Successful authorization replaces the shared credentials for
the organization. For a temporary provider outage, let scheduled retries run.

Repository discovery returns HTTP 503 for temporary failures and HTTP 422
when reconnection is needed. Temporary OAuth responses include a 15-second
retry hint. Job dispatch uses its own bounded retry budget for temporary
credential failures. A required reconnect fails the affected step immediately.
On shutdown, the API stops queueing renewals and waits up to 25 seconds
for active exchanges to finish. Forced termination can still interrupt a write.

## Verify in staging

Start with two 2.34.x replicas and a test connection for each provider.
Upgrade with Recreate and confirm the last old pod exits before any new API
replica starts. Verify a single global trigger, no legacy VCS refresh jobs
after cleanup and no changes to unrelated schedules.

Stop all API replicas across a renewal deadline, then start two replicas
and open repository discovery.
Before renewal finishes, confirm that an expired connection returns HTTP 503
without sending a refresh request. Confirm one scheduled renewal per due
connection and a successful lookup on retry. Repeat with a provider outage,
then restore service and check that the connection recovers. Confirm that a
healthy connection outside the renewal window makes no refresh request.

## Manual rollback to 2.34.x

These checks cover **VCS OAuth renewal jobs only**. A successful VCS renewal
does not verify module polling or the browser's OAuth callback URL.
Version 2.35 removes legacy module refresh jobs, and 2.34 skips modules that
already have versions at startup. Verify [module refresh schedules](https://github.com/terrakube-io/terrakube/issues/3807)
and [OAuth callback URLs](https://github.com/terrakube-io/terrakube/issues/3810) separately.

Plan API downtime and arrange access to the original provider accounts.
A fully migrated installation may need every renewable connection reauthorized.

1. Suspend GitOps and autoscaling. Back up the database. Drain
   all API pods and their workers. Keep the same database and Quartz scheduler
   name. Run one isolated 2.35.0 API replica without ingress and with
   `IO_TERRAKUBE_VCS_RECOVERY_ENABLED=false`.
   This removes the shared job on startup. It does not recreate old schedules.
2. Verify both queries return zero rows, then stop the isolated replica.
   Leave the nullable columns in place. Do not edit Quartz tables directly.

```sql
SELECT sched_name, job_name FROM qrtz_job_details
WHERE job_name = 'TerrakubeV2_VcsOAuthRecovery';
SELECT sched_name, trigger_name FROM qrtz_triggers
WHERE job_name = 'TerrakubeV2_VcsOAuthRecovery'
   OR trigger_name = 'TerrakubeV2_VcsOAuthRecovery';
```

3. Restore the 2.34.x release with traffic restricted to administrators.
   Preview schedules in the correct scheduler. The examples use PostgreSQL
   and the default Quartz prefix. Substitute the actual scheduler name.
   Inspect ambiguous custom callbacks manually. A shared callback does not
   prove that a schedule belongs to a particular connection.

```sql
SELECT v.id, v.name, v.vcs_type, v.callback, j.job_name,
       t.trigger_state, t.next_fire_time
FROM vcs v
LEFT JOIN qrtz_job_details j
  ON j.sched_name = 'schedulerFactoryBean' AND j.job_group = 'DEFAULT'
 AND j.job_class_name = 'io.terrakube.api.plugin.scheduler.ScheduleVcs'
 AND (j.job_name = concat('TerrakubeV2_Vcs_', v.id)
      OR (nullif(v.callback, '') IS NOT NULL
          AND j.job_name = concat('TerrakubeV2_Vcs_', v.callback)))
LEFT JOIN qrtz_triggers t
  ON (t.sched_name, t.job_group, t.job_name) = (j.sched_name, j.job_group, j.job_name)
WHERE v.status = 'COMPLETED' AND v.connection_type = 'OAUTH'
  AND v.vcs_type IN ('GITLAB', 'BITBUCKET', 'AZURE_DEVOPS');
```

4. Leave working schedules alone. Look for a missing trigger, no next fire
   or a persistently failed state. Check paused jobs with the operator.
   For each confirmed missing or broken schedule substitute its reviewed
   connection ID below. Confirm one expected result before committing.
   Use `ROLLBACK` if the result differs. Review legacy null connection types
   separately. This update deliberately excludes them.

```sql
BEGIN;
UPDATE vcs SET status = 'PENDING'
WHERE id IN ('REPLACE_WITH_REVIEWED_ID')
  AND status = 'COMPLETED' AND connection_type = 'OAUTH'
  AND vcs_type IN ('GITLAB', 'BITBUCKET', 'AZURE_DEVOPS')
RETURNING id, name, vcs_type;
-- After reviewing the result, run COMMIT or ROLLBACK.
```

5. In organization VCS settings choose **Connect** for each affected entry
   and authorize with the intended provider account. Existing `ERROR` and
   `PENDING` entries already offer Connect. A status update alone creates no job.
   Repeat the preview and confirm `COMPLETED` and one live trigger with a next
   fire for each connection. Check the API logs for scheduling errors and test
   repository access before reopening traffic. Reconcile automation to the
   restored version. For another upgrade, use the Recreate procedure above.
