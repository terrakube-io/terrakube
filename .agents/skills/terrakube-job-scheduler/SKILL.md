---
name: terrakube-job-scheduler
description: Architecture, execution lifecycle, two-tier queueing, 3-tier global FIFO admission ladder, Redis distributed locking, bounded dispatch retry, inactive job sweeps, heartbeat monitoring, and spool recovery for Terrakube Job processing.
---

# Terrakube Job Scheduler, Queue & Locking Guide

This guide details how Terrakube orchestrates infrastructure jobs, manages its two-tier queue, enforces global FIFO dispatch ordering via a 3-tier admission ladder, applies bounded dispatch-retry backoff, recovers from node/executor failures, and uses Redis distributed locks across clustered API replicas.

---

## 1. High-Level Architecture & Lifecycle

Terrakube coordinates asynchronous job execution across `terrakube-api`, PostgreSQL, Quartz Scheduler, Redis distributed locks/streams, and `terrakube-executor`.

### End-to-End Execution Flow

```mermaid
flowchart TD
    subgraph JobCreation ["1. Creation & Scheduling"]
        User["User / Webhook / CLI\n(POST /api/v1/job)"] --> Hook["JobManageHook\n(Elide POSTCOMMIT)"]
        Hook --> Svc["ScheduleJobService.createJobContext\n(Creates 30s Quartz trigger: TerrakubeV2_Job_<jobId>)"]
        Svc --> Quartz["Quartz Scheduler\n(Fires ScheduleJob.execute)"]
    end

    subgraph AdmissionAndLocking ["2. Locking & Two-Tier Admission"]
        Quartz --> LockAcq{"Acquire Redis ExecutionLease\n(job-execution-lock:<jobId>, TTL 90s, renewed every 30s)"}
        LockAcq -->|Failed / Contended| SkipTick["Skip Tick (Retry in 30s)"]
        LockAcq -->|Acquired| WsLock{"Workspace Locked?\n(workspace.isLocked && !isOwnPrApplyLock)"}
        WsLock -->|Yes| SkipWsLock["Skip Tick & Emit Gauge\n(countJobsHeldByLockedWorkspace)"]
        WsLock -->|No| WsOrder{"Tier 1: Workspace Active Jobs?\n(Earlier unfinished job on same workspace)"}
        WsOrder -->|Yes (Not Plan-Only)| WaitWs["Wait for Earlier Workspace Job"]
        WsOrder -->|No (or Plan-Only Bypass)| FifoLadder{"Tier 2: Global FIFO Admission Ladder"}
    end

    subgraph AdmissionLadder ["3. 3-Tier Global FIFO Admission Ladder"]
        FifoLadder --> CheckRetry{"dispatch-retry.enabled &&\nadmissionDeferralEnabled?"}
        CheckRetry -->|Yes| QueryA["isJobNextInDispatchOrderExecutableNotDeferred\n(Bypasses earlier jobs in backoff)"]
        CheckRetry -->|No| CheckGuard{"reconciliation.admissionGuardEnabled?"}
        CheckGuard -->|Yes| QueryB["isJobNextInDispatchOrderExecutable\n(Bypasses earlier jobs with 0 pending steps)"]
        CheckGuard -->|No| QueryC["isJobNextInDispatchOrder\n(Classic earliest-ID check)"]
    end

    subgraph DispatchExecution ["4. Dispatch & Execution"]
        QueryA -->|Oldest / Next Eligible| DispatchStep["dispatchStepOrDefer()\n(Acquire VCS token, DynamicCredentials, render inputs)"]
        QueryB -->|Oldest / Next Eligible| DispatchStep
        QueryC -->|Oldest / Next Eligible| DispatchStep

        DispatchStep -->|VCS Failure & Attempts < 8| Backoff["DispatchRetryCalculator\n(Exponential backoff: 15s -> 900s\nSets dispatch_next_retry_at)"]
        DispatchStep -->|Success| SendExec["ExecutorService.sendClaimed\n(Claim step in Redis, POST /api/v1/terraform-rs or K8s Job)"]
        SendExec -->|202 Accepted| MarkQueue["Mark Job Status -> 'queue'"]
        MarkQueue --> WakeFIFO["wakeQueueHead()\n(Wakes next eligible FIFO candidate)"]
        WakeFIFO --> RelLock["Release ExecutionLease in finally\n(Token-checked Lua DEL)"]
    end

    subgraph RuntimeLifecycle ["5. Runtime Execution & Doorbell"]
        SendExec -.-> ExecPod["terrakube-executor Pod\n(Runs @Async job worker)"]
        ExecPod --> ExecRunning["Mark Job 'running' via API"]
        ExecPod --> Heartbeat["Publish Heartbeat every 15s\n(SET executor-job-heartbeat:<jobId>, TTL 45s)"]
        ExecPod --> ExecDone["Complete Terraform execution\n(Update step & job status)"]
        ExecDone --> RelGate["Release ExecutorCapacityGate"]
        RelGate --> Doorbell["Publish Redis Doorbell\n(PUBLISH terrakube:executor-available)"]
    end

    subgraph WakeupAndReconciliation ["6. Low-Latency Wakeup & Recovery"]
        Doorbell --> Listener["ExecutorAvailabilityListener\n(API Redis Pub/Sub subscriber)"]
        Listener --> WakeHead["ScheduleJobService.createJobContextNow\n(Wakes FIFO head in < 5ms)"]
        Sweep["JobReconciliationSweep\n(Quartz 30s background audit)"] --> TriggerRepair["Recreate missing Quartz triggers"]
        Sweep --> HeartbeatAudit["Check executor-job-heartbeat\n(Fail dead jobs after warmup period)"]
        Sweep --> ZeroPending["Reconcile zero-pending jobs\n(JobTerminalStateDeriver)"]
        Sweep --> SpoolRecovery["SpoolRecoveryService\n(Drain spooled structured output)"]
        Inactive["InactiveJobs\n(Quartz sweeper for stuck jobs)"] --> TimeoutAudit["Close runs past maxAgeHours (6h)"]
    end
```

---

## 2. Distributed Execution Lock (`Redis`)

### The Problem
In Quartz Scheduler, `@DisallowConcurrentExecution` on `ScheduleJob` only prevents concurrent executions of the **same** `JobDetail` key. Because Terrakube frequently spawns ad-hoc one-shot triggers via `ScheduleJobService.createJobContextNow` (which creates dynamically suffixed keys `TerrakubeV2_Job_<jobId>_<uuid>`), Quartz would otherwise run recurring ticks and event-driven triggers concurrently across multiple API replicas for the same job.

### Lock Specification & Invariants (`ExecutionLease`)
* **Unified Lock Key & Ownership Token**: `ExecutionLease` (`io.terrakube.api.plugin.scheduler.ExecutionLease`) + `ExecutionLeaseContext` manage `job-execution-lock:<jobId>` using a per-hold UUID token (`SET ... NX PX`) and atomic Lua scripts (`RELEASE_SCRIPT`, `renewScript`, `claimScript`, `UNCLAIM_SCRIPT`).
* **TTL & Automatic Renewal**: `90 seconds` (`Duration.ofSeconds(90)`). `ScheduleJob.withExecutionLock()` holds the lease across `doRunExecution()` and renews it every `30 seconds` (`EXECUTION_LOCK_RENEW_INTERVAL`) on a scheduled executor (`LOCK_RENEWAL`), cancelling renewal and releasing via token-checked Lua in `finally` (never deleting a lock whose ownership already expired or moved to another worker).
* **Step Dispatch Claiming (`job-dispatch-claim:<jobId>:<stepId>`)**: Before `ExecutorService.sendClaimed()` submits to an executor, `lease.claimDispatch(stepId)` atomically writes a 5-minute claim (`DISPATCH_CLAIM_TTL`) only if the worker still owns the execution lock. If ownership was lost, `DispatchNotClaimedException` is thrown so the scheduler retains the trigger and retries; `lease.releaseDispatchClaim(stepId)` runs only on `ExecutorUnavailableException`.
* **Shared Protection**: The lease is shared across all components that process or mutate jobs:
  1. `ScheduleJob` (dispatch and state evaluation via `withExecutionLock`)
  2. `InactiveJobs` (stalled job termination via `ExecutionLease.acquire(..., Duration.ofSeconds(90), Duration.ZERO)`)
  3. `JobReconciliationSweep` (heartbeat and trigger remediation via `ExecutionLease.acquire(..., Duration.ofSeconds(90), Duration.ZERO)`)
* **Release Timing**:
  - The lease is released in `finally` once `doRunExecution()` completes (immediately after HTTP `202 Accepted` or K8s Job submission).
  - **CRITICAL**: The lock is **NEVER** held during the long-running execution of Terraform.
* **Fail-Closed Safety**:
  - If Redis is unreachable, `ExecutionLease` acquisition catches `DataAccessException` and returns empty/unacquired.
  - The execution skips the current tick and retries on the next 30s cycle, preventing unprotected parallel execution.

---

## 3. Two-Tier Queue Mechanism

Terrakube isolates and serializes jobs across two independent dimensions:

### Tier 1: Per-Workspace Queue (Workspace Serialization)
Within a single workspace, only one state-modifying job may execute at a time:
* **Predecessor Query**:
  `jobRepository.findByWorkspaceAndStatusNotInAndIdLessThan(workspace, TERMINAL_STATUSES, jobId)`.
  If an older job in the workspace is active (`pending`, `approved`, `queue`, `running`, `waitingApproval`), the candidate job backs off.
* **Plan-Only Bypass**:
  Pure speculative plan jobs (`tclService.isTemplatePlanOnly && !tclService.isCliTemplate`) bypass queueing behind older speculative plans, but must still wait if an active `apply` or `destroy` is running on the workspace.
* **Workspace Lockout Semantics (`workspace.isLocked()`)**:
  - If a workspace is locked, `ScheduleJob` skips execution unless the job is the specific run that owns the PR comment lock (`isOwnPrApplyLock(job)`).
  - Skips are tracked via the `countJobsHeldByLockedWorkspace()` gauge (`terrakube.scheduler.executor.queue.locked.skipped`) without holding up the global FIFO queue for other workspaces.

### Tier 2: Executor Capacity Gating & Pre-Dispatch Checks
* **Persistent Executor Capacity & SSRF**: Persistent executor pods enforce single-tenant concurrency via `ExecutorCapacityGate`. When busy, an executor sets its readiness probe to `REFUSING_TRAFFIC` and returns `503 SERVICE_UNAVAILABLE`. `PersistentExecutorService.getExecutorUrl()` validates workspace/org-configured executor URLs (`workspace.getAgent().getUrl()`, `TERRAKUBE_DEFAULT_EXECUTOR`) via `AgentUrlValidator` (`io.terrakube.agent.ssrf.blockPrivateNetworks=true`), while exempting the operator-configured fallback `io.terrakube.executor.url`.
* **Dynamic Credentials & Bounded Vault Login**: `ExecutorService.loadOtherEnvironmentVariables()` invokes `DynamicCredentialsService` (including `DynamicCredentialsService.runPhase(job, flow)` when `io.terrakube.dynamic.credentials.run-phase.enabled` is active to separate plan vs apply identities via `TERRAKUBE_RUN_PHASE` / `TF_VAR_terrakube_run_phase`). `DynamicCredentialsService.postVaultLogin()` uses a `WebClient` built once per `generateDynamicCredentialsVault` call with `ReactorNettyWebClientFactory.connector(...)`, bounded by `3s` connect timeout, `10s` read timeout, `20s` Reactor `.timeout()` deadline, and `VAULT_MAX_ATTEMPTS = 2`. Besides the default configuration, a workspace can enable up to 10 tagged ones (`ENABLE_DYNAMIC_CREDENTIALS_VAULT_<TAG>` with `_<TAG>` settings, output `VAULT_TOKEN_<TAG>` and `TF_VAR_terrakube_vault_token_<tag>`): all are resolved and checked (required settings, an `http`/`https` `VAULT_ADDR`, a valid auth path) before the first JWT is signed and every JWT is signed before the first login, a blank auth path means `jwt` and a blank namespace sends no `X-Vault-Namespace`, one `WebClient` serves all the logins, each login is bounded by the per-login deadline and all of them together by `io.terrakube.dynamic.credentials.vault.total-deadline-seconds` (`40s`), and `generateDynamicCredentialsVault` is not `@Transactional`, so no database connection is held during the logins. Credential failures throw `DynamicCredentialsException`. Terminal failures become `ExecutionException` and fail the job immediately; transient KMS failures (throttling, 5xx, network I/O, and SDK timeouts) preserve their retry classification through Nimbus and become `DispatchRetryableException`, using the existing bounded dispatch retry policy. KMS calls have a 10s total deadline and a 3s attempt deadline. Public keys have a best-effort background warm-up on `ApplicationReadyEvent` and lazy fallback: one lookup at a time, successful results cached for the key ARN, and failures cached for 10s. Signing and JWKS wait up to 3s for an in-flight lookup and reuse its result. Retryable JWKS failures return HTTP 503 with `Retry-After: 10`; permanent failures return HTTP 500 without a retry header. Both use `Cache-Control: no-store`; failed responses are not cached by the controller. Key lookup failures are logged at their source without raw exception causes, once per actual KMS lookup rather than per cached retry. Warm-up failures are logged and never block readiness; warm-up validates `GetPublicKey` access and RS512 compatibility, while `Sign` permission is exercised only when issuing tokens. The API and executor share `DynamicCredentialFlags`: absent flags disable credentials; present flags enable them unless explicitly `false` (case-insensitive, trimmed), which applies to every `ENABLE_DYNAMIC_CREDENTIALS_VAULT_<TAG>` too. Legacy values such as `1` and empty strings must still require credentials before dispatch. The JWT `sub` joins names with `:` (`organization:<org>[:project:<p>]:workspace:<ws>[:run_phase:<phase>]`), so `generateJwt` refuses any organization, workspace or in-subject project name containing `:` (GHSA-46v9-49r4-cgrj). With `ENABLE_AWS_SESSION_TAGS=true`, each session tag is the name itself: `requireTagValue` refuses a name that is blank or not 1-256 characters of `[A-Za-z0-9 _./=+@-]` instead of rewriting it.

---

## 4. FIFO Queue per Executor Target & 3-Tier Admission Ladder

### Monotonic Sequential Key
The primary key `id` is a sequential integer generated by PostgreSQL. Lower `id` values represent older, higher-priority jobs.

### The 3-Tier Admission Ladder
Before dispatching a job, `ScheduleJob` evaluates the 3-tier admission query:

```java
boolean admissionGuard = reconciliationProperties.isAdmissionGuardEnabled();
boolean deferralGuard = dispatchRetryProperties.isAdmissionDeferralActive(admissionGuard);
boolean perTarget = reconciliationProperties.isPerTargetFifoEnabled();
boolean oldest = deferralGuard
        ? jobRepository.isJobNextInDispatchOrderExecutableNotDeferred(job.getId(), perTarget)
        : admissionGuard
            ? jobRepository.isJobNextInDispatchOrderExecutable(job.getId(), perTarget)
            : jobRepository.isJobNextInDispatchOrder(job.getId(), perTarget);
```

### One Queue per Executor Target (TK-49)
With `io.terrakube.api.scheduler.reconciliation.per-target-fifo-enabled` (`SchedulerReconciliationPerTargetFifoEnabled`, default `true`), an earlier job blocks a candidate only when both are sent to the same executor, so an executor that is down or saturated no longer stalls jobs bound for another one. The target key (`JobRepository.JOB_TARGET` / `EARLIER_TARGET` / `CANDIDATE_TARGET`, computed from the job's joined workspace, project and organization in the same pass that reads the job) mirrors `PersistentExecutorService.getExecutorUrl`:
* `agent:<id>` for the workspace's effective agent (`ExecutionSettings.agent`: its own agent, else its project's default agent unless the project inherits, else the organization's default agent);
* `org:<id>` when there is no agent and the organization sets the `TERRAKUBE_DEFAULT_EXECUTOR` global variable;
* `default` otherwise (the cluster's `io.terrakube.executor.url`).

Ordering stays FIFO within a target and per workspace; the locked-workspace, zero-pending-step and dispatch-retry rules apply inside each queue unchanged. Agents or organizations configured with the same URL count as different targets. Ephemeral runs keep bypassing the queue (`isEphemeralCandidate`). The one-argument repository methods keep the single global queue (flag off). A candidate whose target cannot be read (its workspace is gone) fails closed to the global queue: every earlier job blocks it.

* **Queue heads** (`JobRepository.findPerTargetQueueHeads(admissionGuard, deferralGuard)`, returning `QueueHead(jobId, target)`): the oldest job holding a place in each queue, from one `MIN(id) … GROUP BY target` over a derived table, so the cost is linear in the backlog. Never compare the target of every pair of jobs in a query that runs per wake. The guarded variants add the rare dispatchable job that holds no place because an earlier job of its workspace is open with nothing left to run, when it is older than the head of its queue.
* **Target lookup** for code that needs a job's queue (`findExecutorTarget`, `findExecutorTargets`) uses the same SQL expression; do not re-implement it in Java.
* **CLI queue position**: `RemoteTfeService.getRunsQueue` counts only the runs ahead for the same executor target, and adds the executor count that `getOrgCapacity` reports as running, because the Terraform CLI prints `position-in-queue - running`.

```mermaid
flowchart TD
    Candidate["Candidate Job #X"] --> Ladder{"Evaluate Admission Ladder"}
    Ladder -->|Phase 2 Active| TierA["Tier A: isJobNextInDispatchOrderExecutableNotDeferred\nChecks earlier jobs: must have pending steps AND\n(same workspace OR dispatch_next_retry_at <= now)"]
    Ladder -->|Guard Enabled Only| TierB["Tier B: isJobNextInDispatchOrderExecutable\nChecks earlier jobs: must have pending steps remaining"]
    Ladder -->|Legacy Fallback| TierC["Tier C: isJobNextInDispatchOrder\nChecks earlier jobs: any active status"]

    TierA -->|true| Dispatch["Admit to Executor Pool"]
    TierA -->|false| Wait["Back off & Retry"]
    TierB -->|true| Dispatch
    TierB -->|false| Wait
    TierC -->|true| Dispatch
    TierC -->|false| Wait
```

### Invariants of the Admission Queries:
1. **Tier A (Dispatch-Retry-Aware)**:
   Earlier jobs that are in dispatch-retry backoff (`dispatch_next_retry_at > now`) still block jobs in their **own** workspace, but **do not block** jobs in other workspaces from claiming idle executor capacity.
2. **Tier B (Guarded Step-Aware)**:
   Earlier jobs in `pending` or `approved` only block the queue if they actually have executable steps remaining (`NOT EXISTS (steps)` or `EXISTS (step.status = 'pending')`). A job with zero pending steps cannot cause head-of-line blocking.
3. **Tier C (Classic)**:
   Strict FIFO across all active jobs.

### Low-Latency Doorbell (Redis Pub/Sub)
1. When an executor finishes a run, it releases its `ExecutorCapacityGate` and publishes an empty message to Redis channel `terrakube:executor-available`.
2. `ExecutorAvailabilityListener` receives the message and calls `ScheduleJobService.wakeQueueHead()`. With per-target FIFO it wakes the head of every executor queue (`findPerTargetQueueHeads`), since the doorbell does not say which executor freed up (an executor does not know which agent or organization it serves). With the flag off it wakes the single global head (`findNextDispatchable*JobId`). `JobReconciliationService` and workspace unlocks use the same wake.
   * **After a dispatch** `ScheduleJob` calls `ScheduleJobService.onDispatched(jobId)`, which wakes only the head of that job's own queue: the other queues did not move.
   * **Unreachable executors** (`QueueWakeSignals`, Redis key `executor-target-unreachable:<target>`, 30s TTL, seen by every replica): `ExecutorUnavailableException.targetUnreachable()` is true for connection/DNS failures, timeouts and gateway 502/504, and `ScheduleJobService.onExecutorUnavailable` then leaves that queue's head to its own 30s tick, so a dead executor's head does not redo its dispatch preparation (VCS token, variables, dynamic credentials) on every wake. A 503 means the executor is only full: it stays wakeable, since it rings the doorbell when a slot frees. A successful dispatch clears the key; other refusals (a 503, an ephemeral run's Kubernetes error) leave it alone.
   * **One pending wake per head** (`QueueWakeSignals`, Redis key `queue-head-wake:<jobId>`, `SET NX`, 60s TTL): a head with a wake scheduled but not started is not scheduled again, so a doorbell heard by every API replica or a burst of dispatches adds one Quartz one-shot per head. `ScheduleJob.execute` releases the key when the wake (marked `ScheduleJobService.QUEUE_HEAD_WAKE` in its job data) starts, before taking the lock. Both signals fail open when Redis cannot be read: the woken run still takes the `ExecutionLease`.
   * At most `MAX_QUEUE_HEADS_WOKEN` (50) heads are woken at once, in a window that moves on each wake so every queue gets its turn.
   * The one-shot `createJobContextNow` jobs are non-durable, so Quartz deletes them after they fire even when the run had to wait.
3. The next eligible job is dispatched in **< 5 milliseconds**, eliminating the need to wait for the 30-second Quartz polling tick.

---

## 5. Bounded Dispatch-Retry & Backoff

Pre-submission dispatch failures (e.g. VCS access-token acquisition rate limits or transient network failures during VCS discovery) are governed by `DispatchRetryCalculator` (Issues #3665 / #3666):

### Decision Algorithm
```java
public DispatchRetryDecision decide(Job job, Date now, Duration providerRetryAfterHint) {
    int newFailureCount = job.getDispatchFailureCount() + 1;
    Date firstFailureAt = job.getDispatchFirstFailureAt() != null ? job.getDispatchFirstFailureAt() : now;
    long elapsedMinutes = ChronoUnit.MINUTES.between(firstFailureAt.toInstant(), now.toInstant());

    if (newFailureCount >= properties.getMaxAttempts() || elapsedMinutes >= properties.getMaxElapsedMinutes()) {
        return new DispatchRetryDecision(true, newFailureCount, firstFailureAt, null);
    }
    long delaySeconds = backoffSeconds(newFailureCount, providerRetryAfterHint);
    return new DispatchRetryDecision(false, newFailureCount, firstFailureAt,
            Date.from(now.toInstant().plusSeconds(delaySeconds)));
}
```

### Configuration & Backoff Parameters
* **`maxAttempts`**: `8` attempts before failing terminally.
* **`maxElapsedMinutes`**: `60` minutes maximum budget across all retries.
* **`initialBackoffSeconds`**: `15` seconds base delay for attempt 1.
* **Exponential Progression**: $15s \to 30s \to 60s \to 120s \to 240s \to 480s \to 900s$.
* **`maxBackoffSeconds`**: `900` seconds (15 minutes ceiling), also capping provider hints to protect queue liveness.
* **Provider `Retry-After` Support**: Respects upstream VCS rate-limit headers up to `maxBackoffSeconds`.

### Database Columns on `job`
* `dispatch_failure_count` (int): Number of consecutive pre-dispatch failures.
* `dispatch_first_failure_at` (timestamp): Start of the retry window.
* `dispatch_last_attempt_at` (timestamp): Timestamp of the most recent dispatch attempt.
* `dispatch_next_retry_at` (timestamp): Scheduled time before which the job will not be dispatched.
* `dispatch_last_error` (varchar 1024): Sanitized error message describing the failure.

---

## 6. Inactive & Stalled Job Sweeps (`InactiveJobs`)

To prevent orphaned or crashed runs from lingering forever in non-terminal states, `InactiveJobs` runs periodically via Quartz with `@DisallowConcurrentExecution`:

### Sweep Scope & Qualification
* Scans all jobs in `pending`, `approved`, `queue`, and `running`.
* Evaluates `inactiveJobsProperties.expiryOf(job, now, jobRepository)`:
  - **`maxAgeHours` (default: 6 hours)**: Time allowed for execution.
  - **Exclusion of Human Wait Time**: Time spent in `waitingApproval` does not count towards execution age.
  - **Exclusion of Queueing Wait Time**: Time spent waiting behind an earlier active job in the same workspace does not count towards execution age.
  - **`waitingApprovalTimeoutHours` (default: 0 = infinite)**: Optional ceiling on how long a job may wait for human approval before being cancelled.

### Remediation Routine
1. Acquires `job-execution-lock:<jobId>` (90s TTL).
2. Appends `Closed by Terrakube: <reason>` to `job.output`.
3. Sets status to `failed` (or `cancelled` if timed out waiting for approval).
4. Fails any pending steps so notifications reflect the failure cause.
5. Deletes Redis keys and Quartz trigger `TerrakubeV2_Job_<jobId>`.
6. Invokes `jobStatusChangeService.afterStatusChanged(job)`.
7. Updates external VCS commit status checks (GitHub, GitLab, Azure DevOps).

---

## 7. Background Reconciliation, Heartbeat & Spool Recovery

`JobReconciliationSweep` executes every 30 seconds to repair transient inconsistencies:

### 1. Quartz Trigger Repair
* Iterates through active jobs (`pending`, `approved`, `waitingApproval`, `queue`, `running`).
* If an active job has no Quartz trigger (e.g. due to an API crash between trigger deletion and DB commit), re-creates the trigger immediately.

### 2. Executor Heartbeat Expiration
* Executors maintain a periodic heartbeat key in Redis via `JobExecutionWatchdog`: `executor-job-heartbeat:<jobId>` with a **`45`-second TTL** (refreshed every `15` seconds).
* If a job is in `queue` or `running` and its heartbeat key is missing:
  - Honors `REDIS_WARMUP_PERIOD = 90s` after API/Redis startup and `io.terrakube.scheduler.reconciliation.heartbeat-grace-period-seconds` (`300s` default) to prevent premature termination during cold starts or dispatch handoffs.
  - Marks the job as `failed` with message: `Executor heartbeat expired: executor lost or crashed`.

### 3. Zero-Pending Step Resolution
* Jobs that have completed all steps but failed to transition to a terminal state are resolved using `JobTerminalStateDeriver`:
  - `completed`: All steps completed or no changes.
  - `failed`: At least one step failed.
  - `cancelled`: Step was cancelled.
  - `rejected`: Approval was rejected.

### 4. Structured Output Spool Recovery (`SpoolRecoveryService`)
* If an executor is temporarily unable to reach the API to patch context data, it spools structured output and logs to cloud storage (`StorageTypeService`).
* `SpoolRecoveryService` sweeps pending spool records, applies patches to the database context via `contextWriteService`, updates `step.deliveryState` to `RECOVERED` (or `EXPIRED`), and triggers policy evaluation if needed.

### 5. Admin Sweep Endpoint
* `GET` / `POST /admin/v1/scheduler/reconciliation`: Inspects anomalies or triggers a manual reconciliation pass (`ApplyRequest(boolean confirm, List<Integer> jobIds)`).
* Protected by `SchedulerReconciliationAccessService`, requiring `EXECUTOR_SERVICE` or platform `instanceOwner` membership.

---

## 8. Configuration & Operational Tuning Reference

All scheduler parameters are configurable in `application.properties` (using Spring Boot kebab-case keys):

| Category | Property | Default | Description |
|---|---|---|---|
| **Reconciliation** | `io.terrakube.api.scheduler.reconciliation.sweep-enabled` | `true` | Master switch for the 30s background reconciliation sweep |
| **Reconciliation** | `io.terrakube.api.scheduler.reconciliation.auto-remediate` | `true` | Enables automatic transition of zero-pending jobs to terminal states |
| **Reconciliation** | `io.terrakube.api.scheduler.reconciliation.admission-guard-enabled` | `true` | Enables Tier B guarded FIFO queries excluding zero-pending jobs |
| **Reconciliation** | `io.terrakube.api.scheduler.reconciliation.anomaly-grace-seconds` | `300` | Delay before a zero-pending active job is flagged as an anomaly |
| **Reconciliation** | `io.terrakube.scheduler.reconciliation.heartbeat-grace-period-seconds` | `300` | Grace window before missing executor heartbeats fail a job |
| **Dispatch Retry** | `io.terrakube.api.scheduler.dispatch-retry.enabled` | `true` | Master switch for bounded dispatch-retry backoff |
| **Dispatch Retry** | `io.terrakube.api.scheduler.dispatch-retry.max-attempts` | `8` | Maximum pre-submission dispatch attempts before terminal failure |
| **Dispatch Retry** | `io.terrakube.api.scheduler.dispatch-retry.max-elapsed-minutes` | `60` | Maximum overall elapsed time budget for dispatch retries |
| **Dispatch Retry** | `io.terrakube.api.scheduler.dispatch-retry.initial-backoff-seconds` | `15` | Base delay for first dispatch retry attempt |
| **Dispatch Retry** | `io.terrakube.api.scheduler.dispatch-retry.max-backoff-seconds` | `900` | Maximum backoff ceiling (15 minutes) |
| **Dispatch Retry** | `io.terrakube.api.scheduler.dispatch-retry.admission-deferral-enabled` | `true` | Enables Tier A FIFO queries excluding jobs in retry backoff |
| **Inactive Jobs** | `io.terrakube.scheduler.inactive-jobs.max-age-hours` | `6` | Maximum hours a job may stay open before being failed |
| **Inactive Jobs** | `io.terrakube.scheduler.inactive-jobs.waiting-approval-timeout-hours` | `0` | Hours a job may wait for approval before cancellation (0 = disabled) |
| **Spool Recovery** | `io.terrakube.api.scheduler.spool-recovery.enabled` | `true` | Enables recovery of spooled structured output |
| **Spool Recovery** | `io.terrakube.api.scheduler.spool-recovery.batch-size` | `50` | Maximum spooled records drained per recovery run |
| **Spool Recovery** | `io.terrakube.api.scheduler.spool-recovery.cron` | `*/30 * * ? * *` | Quartz cron cadence for spool recovery |
| **Dynamic Creds** | `io.terrakube.dynamic.credentials.run-phase.enabled` | `true` | Separates plan vs apply dynamic credential identities |

---

## 9. Verification & Test Suite Reference

Always run the following automated test suites after making changes to the scheduler or queueing logic:

### Core Scheduler & Dispatch Tests
```bash
mvn test -Dtest="ScheduleJobTest,DispatchRetryCalculatorTest,InactiveJobsTest,InactiveJobsPropertiesTest,JobReconciliationServiceTest,JobReconciliationSweepTest" -pl api -am -Dsurefire.failIfNoSpecifiedTests=false
```

### Full Queue, Metrics & Reconciliation Suite
```bash
mvn test -Dtest="ScheduleJobTest,DispatchRetryCalculatorTest,InactiveJobsTest,InactiveJobsPropertiesTest,JobReconciliationServiceTest,JobReconciliationSweepTest,SchedulerReconciliationAccessServiceTest,SchedulerReconciliationControllerTest,SchedulerThreadPoolValidationTest,ScheduleJobServiceWakeQueueHeadTest,SpoolRecoveryServiceTest,SpoolRecoveryJobTest,SchedulerQueueMetricsTest" -pl api -am -Dsurefire.failIfNoSpecifiedTests=false
```
