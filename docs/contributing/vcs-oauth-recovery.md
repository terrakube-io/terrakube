# Recovering VCS OAuth connections

GitLab, Bitbucket and Azure DevOps OAuth connections share one renewal path.
GitHub, standalone connections and Azure managed identities keep their existing flows.

## Rollout

Drain old API replicas before starting the new version. Old refresh workers do
not honor database claims and could race a new worker on a rotating token.
Liquibase adds three nullable, internal columns to `vcs`. No token backfill is
needed. For rollback, drain new replicas first and leave the columns in place.

## What happens after an outage

The API starts a background scan immediately and repeats it every 15 seconds.
The scan selects up to 32 due connections per replica and uses four workers.
A short Redis lease protects scan dispatch. If Redis is unavailable the next
scan tries again. Set `io.terrakube.vcs.recovery.enabled=false` to disable the
scan. Quartz and request recovery remain active.

Quartz and the scan renew tokens within five minutes of expiry. An existing
`ERROR` connection with a refresh token is eligible immediately. If the access
token has expired, a VCS request can renew it directly. A competing request
waits up to three seconds for the owner, then reports temporary unavailability.
Requests can continue using a valid token during a temporary provider outage.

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
Confirm one successful renewal per due connection and a successful lookup
without waiting for the regular Quartz run. Repeat with a provider outage,
then restore service and check that the connection recovers. Confirm that a
healthy connection outside the renewal window makes no refresh request.
