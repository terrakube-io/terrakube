# Monitor Terrakube jobs

Scrape **each API pod** on the OpenTelemetry Prometheus exporter (normally
`:9464/metrics`). The chart exposes a pod port named `metrics` when
`api.otel.enabled` and the metrics settings are configured. A PodMonitor
can select it. Scraping a load-balanced service as one target can mix
independent counters. No additional public HTTP endpoint is required.

The API buildpack image defaults `OTEL_INSTRUMENTATION_MICROMETER_ENABLED`
to `true`. This allows the existing Java agent to receive Spring meters
when telemetry is enabled. For custom images enable the Micrometer
instrumentation on the agent explicitly. This also exports other Spring
meters. Check for overlapping scrape jobs if you already collect Actuator
metrics. Verify that `terrakube_scheduler_executor_queue_depth` and
`terrakube_job_outcomes_total` appear on the same target.

## Access and opt-out

**Restrict scrape access and dashboard access before upgrading.** Detailed
series include workspace names and identifiers across organizations. Anyone
who can read these samples can see the labels independently of Terrakube
permissions. Unique run IDs create new series over time. To omit these rows
and skip their query, append the following entry to the Helm API environment
and roll out the API pods.

```yaml
api:
  env:
    - name: JobMetricsDetailedEnabled
      value: "false"
```

This keeps counts, approval age, freshness, outcomes and scheduler metrics.
Prometheus retains earlier samples according to its retention settings.

## Interpret a snapshot

Each replica reads the shared database at startup and 60 seconds after
each refresh finishes. The new snapshot queries run independently of scrapes.
Deleted jobs and deleted workspaces are excluded. A failed query keeps the
previous values and success timestamp. Check both the scrape target's `up`
and the snapshot timestamp before acting on a zero count.

| Series | Meaning |
| --- | --- |
| `terrakube_admin_jobs{status}` | Retained rows in each job status. Use `status="waitingApproval"` for the approval count. |
| `terrakube_admin_oldest_approval_age_seconds` | Seconds since the earliest last update among waiting approvals, or zero if empty. Metadata edits can shorten this estimate. |
| `terrakube_admin_action_run_updated_timestamp_seconds{reason,run_id,workspace,workspace_id,trigger}` | Unix seconds of the last update. Includes every waiting approval and only those workspaces whose newest retained job by ID failed. Reasons are `waitingApproval` and `failed`. |
| `terrakube_admin_metrics_last_success_timestamp_seconds` | Unix seconds of the last successful job snapshot, zero before first success. Covers this collector only. |

When a new run starts, the preceding failure drops from the next successful
snapshot. A waiting approval stays visible while newer jobs wait behind it.
Authorized users can open `/workspaces/<workspace_id>/runs/<run_id>` in the UI.
For dispatch delays see the [queue liveness guide](zero-pending-job-reconciliation.md).

For shared gauges, select a single fresh replica per deployment. Here is an
example that picks the most recently refreshed target and drops stale values.
Adapt target and deployment labels to your scrape configuration.

```promql
terrakube_admin_jobs{status="waitingApproval"}
and on (cluster, namespace, instance)
topk by (cluster, namespace) (1,
  terrakube_admin_metrics_last_success_timestamp_seconds > time() - 180
)
```

## Count recent outcomes

`terrakube_job_outcomes_total{trigger,outcome}` counts transitions observed
on each API replica. Outcomes are `completed`, `noChanges`, `failed`,
`cancelled` and `rejected`. Triggers use persisted JobVia names such as
`Github`, `CLI` and `Schedule`, with `unknown` for unrecognized values.
The outcome label reflects the stored status. A Terraform plan with no
changes currently finishes as `completed` with `planChanges=false`. Only an
actual transition to `noChanges` increments that label. Creating an already
completed state-upload record does not emit a transition.

Apply `increase` to each counter before aggregating replicas so resets are
handled independently. Include labels that identify a single deployment.

```promql
sum by (cluster, namespace, trigger, outcome) (increase(terrakube_job_outcomes_total[1h]))
```

```promql
sum by (cluster, namespace, trigger, outcome) (increase(terrakube_job_outcomes_total[24h]))
```

These estimates can be fractional. They require scrape history. A crash
after commit or before a scrape may lose an increment. Changes before
monitoring began are not reconstructed from retained jobs.

Optionally install [these recording rules](job-outcomes.rules.yml) in
Prometheus to query `terrakube_admin_recent_job_outcomes{window="1h"}`
or `terrakube_admin_recent_job_outcomes{window="24h"}`. Run
`promtool test rules job-outcomes.test.yml` from this directory to check
the example with two replicas and separate namespaces.
