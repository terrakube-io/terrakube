# Recovering VCS OAuth connections

GitLab, Bitbucket and Azure DevOps OAuth connections share one renewal path.
GitHub, standalone connections and Azure managed identities keep their existing flows.

## Rollout

Drain old API replicas before starting the new version. Old refresh workers do
not honor database claims and could race a new worker on a rotating token.
Liquibase adds three nullable, internal columns to `vcs`. No token backfill is
needed. For rollback, drain new replicas first and leave the columns in place.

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
Set `io.terrakube.vcs.recovery.enabled=false` across the deployment to remove
the shared sweep job at startup. Per-connection Quartz jobs remain active.
Remove the sweep before rolling back to a version that lacks its Quartz job
class.

Quartz handles all automatic renewal. The sweep and per-connection jobs
renew tokens within five minutes of expiry. An existing `ERROR` connection
with a refresh token is eligible for recovery.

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
  exponential backoff and jitter capped at 15 minutes. A longer provider
  `Retry-After` takes precedence. Check connectivity, rate limits and OAuth
  app configuration if this persists.
- **reconnect** means the provider returned `invalid_grant`. The API clears
  the unusable credentials and marks the connection `ERROR`. Reauthorize it
  in VCS settings. Existing errors without refresh tokens also need this step.

Repository discovery returns HTTP 503 for temporary failures and HTTP 422
when reconnection is needed.

## Verify in staging

Use a test connection for each provider. Stop all API replicas across a
renewal deadline, then start two replicas and open repository discovery.
Before renewal finishes, confirm that an expired connection returns HTTP 503
without sending a refresh request. Confirm one scheduled renewal per due
connection and a successful lookup on retry. Repeat with a provider outage,
then restore service and check that the connection recovers. Confirm that a
healthy connection outside the renewal window makes no refresh request.
