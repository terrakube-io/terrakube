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

The scheduler releases the Redis step claim after staging a pull offer, including
when another job wins the last slot. SQL protects the live offer and accepted
attempt. Each API replica with outstanding polls fetches active offers in one
indexed query every 500 ms and matches both runner and poll IDs locally.
Idle runners log polling failures on status changes and back off to about one
minute between retries.

The runner list includes active runners, every unresolved assignment and
runners seen in the last 24 hours. Hourly cleanup removes terminal assignments
30 days after their deadline and offline runners unseen for 30 days with no
remaining assignments. If an idle Pod reconnects after its identity was pruned,
it receives HTTP 401. Check the current enrollment Secret and replace the entire
Pod so its init container can enroll a new key. Restarting only the supervisor
reuses the stale identity. Drained and revoked keys stay blocked until Agent deletion.
Deletion requires removing references and reconciling outstanding assignments.

A rejected run stays rejected while Quartz retries its approval step’s `onReject`
commands for up to five minutes from the job update. An outstanding offer can
finish its 30-second lease. Once accepted, normal lease and operator hold rules
apply. A finished or manually resolved attempt is never reissued.
For a remote-content hook the worker can request a one-minute download token
for the specific configuration version on the rejected job. It requires a live
pull lease and nonterminal step and cannot read state or renew a service lease.

## Trust boundaries

The init container and supervisor each call `GET /executor/v1/csrf` over HTTPS.
They retain the secure host-only cookie and send the returned token in
`X-XSRF-TOKEN` on POST requests. This works across API replicas without sticky
sessions. The token alone grants no access to assignments. Registration still
requires the enrollment secret and proof of key ownership. Work requests require
a signed proof from an enrolled runner.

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
Revoke the old runner and replace the entire Pod. Confirm the old worker has
stopped and inspect provider activity and state before using **Release hold**.
If neither the job nor its assigned step has ended, cancel the job first. A
completed step can be released without cancelling a job awaiting approval.
If job history was deleted, an operator can still release the orphaned hold
after the same worker and state checks. Deletion never releases it automatically.
After the release commits, the API wakes the Agent queue. A supervisor with a stale assignment fails closed
on a rejected report. Restarting just that container preserves the assignment
in the Pod volume and can cause a restart loop. Never approve a replacement apply based on a
timeout alone. Drain workers and reconcile all holds before changing the Agent,
disabling pull or rolling back any API replica. Leave additive database changes in place.

If the claim response was lost and the run still shows `queue`, the run page
does not offer cancellation. After confirming the old worker has stopped, an
operator with approve permission can send an authenticated
`PATCH /api/v1/organization/{organizationId}/job/{jobId}` with content type
`application/vnd.api+json`. Replace `{jobId}` in both the URL and body.

```json
{"data":{"type":"job","id":"{jobId}","attributes":{"status":"cancelled"}}}
```

Verify the terminal status before releasing the hold. If Redis is unavailable,
proof verification fails closed with HTTP 503. Supervisors retry reports with
fresh proofs. A prolonged outage can still trigger lease expiry and require
the recovery steps above.

## Minikube verification

The [repeatable test](../e2e/minikube/pull-agent-cross-namespace.spec.ts) used
Terraform 1.16.1, Minikube 1.38.1, kubectl 1.35.12, Helm 4.3.3 and branch images.
It ran on a single cluster with Calico. This tests namespace isolation and
outbound HTTPS. Cross-cluster connectivity and untrusted tenant isolation
require separate verification.

| Observation | Evidence |
|---|---|
| Two API replicas and the push control in terrakube, three two-container Pods in terrakube-pull, no remote Service or Ingress | [Rendered kubectl output](pull-executors/namespaces.png) |
| Run 49 waited for a runner while push run 50 completed, then finished without resubmission | [CLI plan](pull-executors/pull-run.png) |
| Concurrent applies 53–55, replacement of one idle Pod, then applies 56–58 and destroys 59–61. The old runner had one unclaimed offer expire. Its replacement accepted work | [Three assignments after replacement](pull-executors/busy.png) |
| CLI workflow with approval, no changes, discarded apply and destroy | [Pull run 62](pull-executors/pull-apply.png) and [push run 67](pull-executors/push-apply.png) |
| Additional UI push control with explicit approval, followed by teardown | [Run 73 awaiting approval](pull-executors/push-approval.png) |

The fixture used terraform_data, with no cloud account. Both CLI workspaces unlocked
after destroy. Database inspection found no duplicate accepted step and no push
assignment in the pull table. The legacy plan used a separate release with its own
credentials in tk-legacy. Both transports completed another plan after restoration.

The post-review rerun on application a8ed84fc7 and chart 19a0425 used a fresh
Agent. Plans 78 and 79 verified offline pickup and push availability. Runs
80–82 and 86–88 exercised the pool before and after replacing a Pod.
[The replacement runner and its peers accepted three simultaneous destroy jobs](pull-executors/after-review.png).
The independent push controls completed runs 83–85 and the UI approval flow completed run 89.
