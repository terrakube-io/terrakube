# Persistent outbound executors

This experimental feature requires compatible API, UI, executor and chart builds.
Enable zero-secret execution and per-target FIFO on all API replicas before setting
`ExecutorPullEnabled=true`. Never run a mixed scheduler fleet while pull jobs are eligible.
Existing Agents default to PUSH. A PULL Agent has no executor URL. Create a separate
Agent for each trust boundary and select it using the existing execution settings.

## Dispatch

```mermaid
sequenceDiagram
  participant I as Registration init
  participant S as Supervisor
  participant W as Worker
  participant A as API replicas
  participant D as Shared database
  I->>A: Enrollment credential and proof of Pod key
  A-->>I: Runner ID
  W->>S: Ready with ephemeral response key
  S->>A: Signed long poll
  A->>D: Reserve idle slot for FIFO head and store encrypted context
  A-->>S: Opaque offer ID and deadline
  S->>A: Signed claim
  A->>D: Check routing and compare and set acceptance
  A-->>S: Context encrypted to worker key
  S->>W: Deliver envelope
  W->>A: Normal running, logs, state and terminal callbacks
  S->>A: Signed heartbeats and completion
```

Quartz still orders jobs. An open poll is one available slot. The API locks the Agent's
authority row when allocating and counts live assignments against its concurrency limit.
Offering work leaves the job eligible until acceptance. Any replica can handle the claim.
A claim commits the dispatch and binds scoped execution tokens to the attempt. A lost
claim response can therefore require operator intervention. The worker's normal running
update remains separate from acceptance.

## Trust boundaries

The enrollment token is reusable and scoped to one Agent. Anyone who can read it can
add a worker to that Agent. Rotate it under Agent settings, update the external Secret
and verify a new Pod before replacing idle replicas. Revoking enrollment leaves existing
Pod keys valid. Revoke individual runners separately. Keep tokens, signed proofs and
request bodies out of reverse proxy logs.

The init container generates a Pod key. The supervisor signs each operation and
argument using that key. The API verifies audience, time, subject, signature and nonce
using shared replay storage. This protocol uses server-authenticated HTTPS. The
registration authority and runner keys are separate from the worker's response key.
The two containers share a memory-backed handoff directory and the Pod network.
Only run mutually trusted configurations on a persistent pool. Treat all processes
with Pod exec, Secret read or Deployment edit privileges as administrators of the pool.
Enforce network isolation and restrict metadata access independently.

For demand monitoring a superuser can POST to
`/agents/v1/{id}/metrics/rotate` and retain the returned token once. Send it in
`X-Metrics` to GET `/executor/v1/demand` for pending and busy counts, including
when zero runners are online. POST to the corresponding metrics/revoke endpoint to
disable it. Run a fixed replica count until scale-in is coordinated with draining.

## Incident handling

Unclaimed offers expire after 30 seconds. An accepted attempt missing its 90-second
lease becomes ORPHANED and blocks further dispatch for its workspace. An expired
lease invalidates API authority but cannot cancel external infrastructure operations.
Stop the old worker, inspect provider activity and state, and cancel any unfinished
job before using **Release hold**. Never approve a replacement apply based on a
timeout alone. Drain workers and reconcile all holds before changing the Agent,
disabling pull or rolling back any API replica. Leave additive database changes in place.
