---
name: terrakube-internal-tokens
description: Internal token classification taxonomy, live step-bound token validation, microservice authorization for Executor and Registry, granular Elide security checks, dynamic PID namespace isolation, ephemeral secrets zero-overwrite shredding, and state/context gateway protections.
---

# Terrakube Internal Token Architecture & Microservice Access Control Guide

Bootstrap authentication adds an absolute deadline and purpose to the existing classification. Only service credentials refresh. Check active job and step ownership. Rejection hooks get a short nonrenewable window. Separate HTTP state, managed registry init, script and remote credentials. Test each at its intended consumer and reject other purposes. See [the rollout guide](../../../docs/ops/zero-secret-executor.md) for mode-specific defaults. Legacy examples below assume bootstrap is disabled.


This guide details the internal token classification taxonomy, live step-bound token validation, microservice permissions for `executor` and `registry`, Elide JSON:API security checks, runtime process isolation, ephemeral secrets lifecycle, and security hardening patterns across Terrakube.

---

## 1. High-Level Architecture & Token Classification Taxonomy

```mermaid
flowchart TD
    subgraph TokenIssuance ["1. Token Minting"]
        ExecDaemon["Executor Backend Daemon\n(sub: TerrakubeInternal (EXECUTOR), no workspaceId)"]
        RegDaemon["Registry Daemon (RegistryTokenService)\n(sub: TerrakubeInternal (REGISTRY), no workspaceId)"]
        Runner["Step Runner Token (WorkspaceSecurityImpl)\n(carries: workspaceId, organizationId, jobId, stepId, jti: jobId-stepId)"]
        UserToken["User / Federated Identity\n(Dex OIDC, PAT, or GitHub Actions JWT)"]
    end

    subgraph TokenClassification ["2. Token Classification (InternalTokenClassifier)"]
        Classifier{"InternalTokenClassifier.classify(claims)"}
        ExecDaemon --> Classifier
        RegDaemon --> Classifier
        Runner --> Classifier
        UserToken --> Classifier

        Classifier -->|iss != TerrakubeInternal| NotInternal["NOT_INTERNAL\n(User/PAT/Federated)"]
        Classifier -->|iss == TerrakubeInternal + workspaceId| WsExecutor["WORKSPACE_EXECUTOR\n(Step Runner)"]
        Classifier -->|iss == TerrakubeInternal + sub=EXECUTOR| SvcExec["EXECUTOR_SERVICE\n(Executor Daemon)"]
        Classifier -->|iss == TerrakubeInternal + sub=REGISTRY| SvcReg["REGISTRY_SERVICE\n(Registry Daemon)"]
        Classifier -->|iss == TerrakubeInternal + unknown/legacy sub| Unknown["UNKNOWN_INTERNAL\n(Fail Closed: 0 Permissions)"]
    end

    subgraph SecurityPipeline ["3. Authentication & Live Revocation"]
        WsExecutor --> ActiveStep{"ActiveStepTokenValidator\n(OAuth2TokenValidator)"}
        ActiveStep -->|step.status in terminal status| TokenRevoked["Reject HTTP 401 / 403\n(Live Step Revocation)"]
        ActiveStep -->|step.status active (running, queue)| TokenAllowed["Token Valid"]

        DexGroup["DexGroupServiceImpl\n(isServiceMember / getEffectiveGroups)"]
        SuperUser["IsSuperUser check"]

        WsExecutor -.->|Deny Groups / Deny Superuser| DexGroup
        SvcExec -.->|Deny Groups / Deny Superuser| DexGroup
        SvcReg -.->|Deny Groups / Deny Superuser| DexGroup
        Unknown -.->|Deny Groups / Deny Superuser| DexGroup

        NotInternal -->|Evaluate user groups & superuser| DexGroup
    end

    subgraph AccessGateways ["4. Resource Authorization & Security Gateways"]
        TokenAllowed --> ElideChecks["Elide Checks (io.terrakube.api.rs.checks.*)"]
        TokenAllowed --> StateGate["StateService\n(Remote state read & flow-type write gate)"]
        TokenAllowed --> ContextGate["JobLogAccessService\n(Job context read & write gate)"]
        TokenAllowed --> VersionGate["JobResolvedVersionController\n(Pinned version mutation gate)"]

        ElideChecks -->|IsExecutorService| AllowExec["Executor Daemon Endpoints"]
        ElideChecks -->|IsRegistryService| AllowReg["Registry Metadata & Tarballs"]
        ElideChecks -->|ExecutorReadJob / ExecutorReadJobStep| AllowRunner["Exact Job/Step UUID Matched Read"]
        ElideChecks -->|ReadPrivateKey / ReadAccessToken| DenyRunner["Denied to Runners (Registry Only)"]
    end

    subgraph ChildRuntime ["5. Executor Child Process Hardening"]
        Launcher["ProcessLauncher (unshare)\n(Linux PID namespace isolation)"]
        ProcFs{"Parent /proc/$ppid/environ"}
        Launcher -->|PID Isolation Blocks| ProcFs
        EnvSanitize["clearEnvironment() + SAFE_SYSTEM_ENV\n(Strips InternalSecret, Redis, DB passwords)"]
        Shredder["InternalSecretLoader.shredAndDeleteFile()\n(In-place zero overwrite & deletion)"]
        EphemeralRc["~/.terraformrc\n(Purged in ExecutorJobImpl finally block)"]
    end
```

### Classification Taxonomy (`InternalTokenType`)

All JWT tokens handled by Terrakube API are categorized using `io.terrakube.api.plugin.security.token.InternalTokenClassifier`:

```java
public enum InternalTokenType {
    NOT_INTERNAL,       // Real user identities: Dex OIDC, PAT, or Federated tokens
    WORKSPACE_EXECUTOR, // Per-job runner tokens (iss=TerrakubeInternal, carries workspaceId)
    EXECUTOR_SERVICE,   // Executor backend daemon (iss=TerrakubeInternal, sub=TerrakubeInternal (EXECUTOR), no workspaceId).
                        // Names one job in its jobId claim and reaches only that job: see ExecutorServiceScope
    REGISTRY_SERVICE,   // Registry backend daemon (iss=TerrakubeInternal, sub=TerrakubeInternal (REGISTRY), no workspaceId)
    UNKNOWN_INTERNAL    // Legacy or forged internal token (missing/unrecognized subject without workspaceId) -> FAIL CLOSED
}
```

### Classification Rules

| Token Category | Claim Criteria | Target Identity & Privileges |
|---|---|---|
| `NOT_INTERNAL` | `claims == null` OR `iss != "TerrakubeInternal"` | Human users, Personal Access Tokens (PAT), or Federated OIDC (GitHub Actions). Evaluated for user groups and platform administrator roles. |
| `WORKSPACE_EXECUTOR` | `iss == "TerrakubeInternal"` AND non-empty `workspaceId` | Ephemeral step runner tokens passed to Terraform CLI, Bash scripts, or Groovy runners. Scoped to exact `organizationId`, `workspaceId`, `jobId`, `stepId`, with deterministic `jti = jobId-stepId`. |
| `EXECUTOR_SERVICE` | `iss == "TerrakubeInternal"` AND no `workspaceId` AND `sub == "TerrakubeInternal (EXECUTOR)"` | Backend Executor daemon. Zero user groups, zero superuser status. Scoped to the job in its `jobId` claim (`ExecutorServiceScope`): that job, its steps, its workspace and its organization, and nothing else. Without a `jobId` it reaches nothing. |
| `REGISTRY_SERVICE` | `iss == "TerrakubeInternal"` AND no `workspaceId` AND `sub == "TerrakubeInternal (REGISTRY)"` | Backend Registry daemon. Zero user groups, zero superuser status. Authorized only via dedicated microservice checks (`IsRegistryService`). |
| `UNKNOWN_INTERNAL` | `iss == "TerrakubeInternal"` without `workspaceId` and unrecognized or legacy subject (e.g. `TerrakubeInternal (TOKEN)`) | **Fails closed**. Categorized with zero permissions across all endpoints. |

---

## 2. Live Step-Bound Token Revocation (`ActiveStepTokenValidator`)

To prevent replay or abuse of runner tokens outside the lifetime of their executing step, Terrakube implements live step status validation:

### Implementation Architecture
`ActiveStepTokenValidator` implements Spring Security's `OAuth2TokenValidator<Jwt>` and is plugged into the Nimbus JWT decoder chain in `DexAuthenticationManagerResolver` and `StateService`:

```java
// DexAuthenticationManagerResolver.java
decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
        new JwtTimestampValidator(),
        new ActiveStepTokenValidator(stepRepository)
));
```

### Step Resolution & Terminal Status Rejection
1. **Extraction**:
   - Inspects `stepId` claim directly.
   - If missing, extracts `stepId` from the compound `jti` claim (`jobId-stepId`), where two 36-character UUIDs separated by a hyphen have length $\ge 73$ with the hyphen at index 36.
2. **Database Verification**:
   - Queries `stepRepository.findById(stepUuid)`.
   - Rejects with `invalid_token` if the step does not exist.
3. **Terminal Status Invalidation**:
   - If `step.getStatus()` is in any terminal state, the token is immediately rejected with HTTP 401:
     ```java
     public static boolean isTerminalStatus(JobStatus status) {
         if (status == null) {
             return true;
         }
         return switch (status) {
             case completed, failed, cancelled, rejected, noChanges, notExecuted, NeverExecuted -> true;
             case running, queue, pending, waitingApproval, approved -> false;
             default -> true; // fail-closed on unknown status
         };
     }
     ```
   - **Security Guarantee**: Even if a runner token has 60 minutes of nominal expiration remaining, the moment a step transitions to `completed`, `failed`, or `cancelled`, the token is instantaneously revoked across all Terrakube API endpoints.

---

## 3. Access Controls & Revocation of Blanket Trust

### Blanket Group Membership Revocation (`DexGroupServiceImpl`)
Internal machine tokens (`WORKSPACE_EXECUTOR`, `EXECUTOR_SERVICE`, `REGISTRY_SERVICE`, `UNKNOWN_INTERNAL`) MUST NEVER be granted user group membership:

```java
@Override
public boolean isServiceMember(User user, String group) {
    JwtAuthenticationToken principal = (JwtAuthenticationToken) user.getPrincipal();
    Map<String, Object> tokenAttributes = principal.getTokenAttributes();
    if (InternalTokenClassifier.classify(tokenAttributes) != InternalTokenType.NOT_INTERNAL) {
        log.debug("Internal machine token ({}) cannot have user service group membership for group {}",
                tokenAttributes.get("sub"), group);
        return false; // ALWAYS FALSE for internal machine tokens
    }
    return isMember(user, group);
}

@Override
public Set<String> getEffectiveGroups(User user) {
    JwtAuthenticationToken principal = (JwtAuthenticationToken) user.getPrincipal();
    Map<String, Object> tokenAttributes = principal.getTokenAttributes();
    if (InternalTokenClassifier.classify(tokenAttributes) != InternalTokenType.NOT_INTERNAL) {
        return Collections.emptySet(); // Machine tokens have NO effective user groups
    }
    ...
}
```

### Superuser Privilege Lockdown (`IsSuperUser`)
Machine tokens cannot claim platform superuser status:

```java
@Override
public boolean ok(User user) {
    if (user != null && user.getPrincipal() instanceof JwtAuthenticationToken jwt) {
        Map<String, Object> claims = jwt.getTokenAttributes();
        if (InternalTokenClassifier.classify(claims) != InternalTokenType.NOT_INTERNAL) {
            return false; // UNCONDITIONALLY DENIED
        }
    }
    ...
}
```

> [!WARNING]
> **Anti-Pattern Warning**: Never check only `if ("TerrakubeInternal".equals(jwt.getClaims().get("iss")))`. Always classify the token with `InternalTokenClassifier.classify()` to distinguish between daemon tokens, runner tokens, and forged/unrecognized internal tokens.

---

## 4. Microservice & Granular Elide Security Checks

### 1. Dedicated Microservice Checks
Microservice operations are strictly partitioned using dedicated Elide `@SecurityCheck` components:

* **`IsExecutorService` (`user is an executor service`)**:
  Matches `InternalTokenType.EXECUTOR_SERVICE` tokens **for the job they name**. It is an `OperationCheck` that compares the entity (`Job`, `Step`, `Address`, `History`, `Variable`, `Workspace`, `Organization`) with the job in the token's `jobId` claim through `ExecutorServiceScope`; any other entity, and a token without a job, is refused. For `History` it covers reading the state versions of the job's workspace.
* **`ExecutorServiceCreateHistory` (`executor service create history`)**:
  The executor daemon recording a state version: for the workspace of its job, and with that job in `jobReference`. One without a job, or of another job, is refused. `History` is written by `EXECUTOR_SERVICE` and super services only: per-job runner tokens may not write it, and the executor never updates one (there is no executor rule in its update permission).
* **`ExecutorServiceManageJob` (`executor service manage job`)**:
  The executor daemon writing its job. On top of naming the job, the job has to be executing (`pending`, `approved`, `queue` or `running` when the request read it, `Job.statusWhenRead`). On a job that waits for approval or is finished the executor writes nothing: not the plan, its artifacts, the commit, the branch or the approvers. `Job.status` keeps `user is an executor service`, because `JobApprovalHook` decides on status moves.
* **`ExecutorServiceManageJobStep` (`executor service manage job step`)**:
  The executor daemon updating a step. The token has to name the step (`stepId`) as well as its job, so a token for one step cannot complete another step of the job (such as the approval that follows a plan).
* **`WorkspaceReadFilter` (`workspace read filter`)**:
  Also decides what an `EXECUTOR_SERVICE` token reads of `Workspace` (the workspace of its job). `Workspace` is listed through this `FilterExpressionCheck`, and an `OperationCheck` next to it would stop Elide from paginating workspaces.
* **`IsRegistryService` (`user is a registry service`)**:
  Matches exclusively `InternalTokenType.REGISTRY_SERVICE`.

### 2. Granular Workspace Runner Security Checks (`io.terrakube.api.rs.checks.executor.*`)

Ephemeral runner tokens (`WORKSPACE_EXECUTOR`) are strictly bounded by exact entity UUID matching:

| Check Class | Elide Rule String | Validated Claims vs Entity Attributes |
|---|---|---|
| `ExecutorReadOrganization` | `executor read organization` | `token.organizationId == org.id` |
| `ExecutorReadWorkspace` | `executor read workspace` | `token.workspaceId == workspace.id` |
| `ExecutorReadJob` | `executor read job` | `token.workspaceId == job.workspace.id && token.jobId == job.id` |
| `ExecutorReadJobStep` | `executor read job step` | runner token, `token.workspaceId == step.job.workspace.id`, and `token.stepId == step.id` or `token.jobId == step.job.id` |
| `ExecutorReadHistory` | `executor read history` | `token.workspaceId == history.workspace.id` |

Runner tokens have **no write access** to `Job` or `Step` (the former `ExecutorManageJob` / `ExecutorManageJobStep` checks were removed in GHSA-jh8m-j8wq-fx4j). The code a step runs holds its runner token, and with write access it could report its own result, complete its step early, or change the commit, branch or plan of the steps that follow an approval. Every write comes from the executor daemon with the `EXECUTOR_SERVICE` token of the job.

### 3. Sensitive Resource Invariants
Runner tokens are explicitly rejected from reading sensitive infrastructure credentials:
* **SSH Private Keys (`ReadPrivateKey`)**: Permitted exclusively to `IsRegistryService`.
* **VCS Access Tokens (`ReadAccessToken`)**: Permitted exclusively to `IsRegistryService`.
* **GitHub App Installation Tokens (`ReadGitHubAppInstallationToken`)**: Permitted exclusively to `IsRegistryService`.
* **Notification Signing Secrets (`ReadNotificationSigningSecret`)**: Unconditionally returns `false` (strictly write-only).
* **Cross-Workspace History or State**: Rejects if entity workspace ID does not match token claim.

### 4. Entity Field Protection (`@Exclude`)
Any JPA `@Entity` field containing executable workflows, templates, or internal state machine data MUST be annotated with `@Exclude`:

```java
// io.terrakube.api.rs.job.Job (and deprecated Schedule.tcl)
@Exclude
@Column(name = "tcl")
private String tcl;
```
This prevents malicious actors from injecting arbitrary workflow YAML templates during Job creation or update via JSON:API or GraphQL.

---

## 5. State & Context Gateway Protections

### 1. State Service Gateway (`StateService`)
The Terraform state storage endpoint enforces multi-layered authorization:

* **Internal Token State Access (`validateInternalTokenStateAccess`)**:
  - `EXECUTOR_SERVICE`: Granted for the workspace of the job the token names (`ExecutorServiceScope.coversWorkspace`), denied for every other workspace and for a token without a job.
  - `UNKNOWN_INTERNAL` and `REGISTRY_SERVICE`: Denied.
  - `WORKSPACE_EXECUTOR`:
    - Direct access: Authorized ONLY for its own `workspaceId` and matching `organizationId`.
    - Cross-workspace write: **Unconditionally denied**.
    - Cross-workspace read (`terraform_remote_state`): Permitted ONLY if the target workspace belongs to the same organization AND either has `globalRemoteState = true` OR lists the caller's workspace ID in `sharedIds`.
* **Step Flow-Type Write Enforcement (`isStepWriteAuthorized`)**:
  - Validates the step flow type via `tclService.getFlowTypeForStep(job, step.getStepNumber())`.
  - State mutation (`GET` / `POST` / `PUT` / `DELETE` to `/tfstate/v1/organization/{organizationId}/workspace/{workspaceId}/backend/terraform.tfstate` in `TerraformStateController`) is restricted strictly for writes (`POST` / `PUT` / `DELETE`) to:
    - `terraformApply`
    - `terraformDestroy`
    - `customScripts`
  - **Security Invariant**: `terraformPlan` steps are strictly prevented from writing state, neutralizing rogue providers or malicious code executing during speculative plans.

### 2. Job Log & Context Access Gateway (`JobLogAccessService`)
* **`EXECUTOR_SERVICE`**: Granted read and write access to the context and console output of the job its token names, and to no other job. Live log lines (`POST /logs`) are accepted only when every line belongs to that job.
* **`WORKSPACE_EXECUTOR`**: Strictly bounded to matching `jobId` and `workspaceId`.
* **Federated Identifiers**: Can read job logs through team permissions but are barred from calling `canWriteContext()`.

### 3. Pinned Version Gateway (`JobResolvedVersionController`)
* Pinned Terraform/OpenTofu version registration (`PUT /version/v1/organization/{orgId}/job/{jobId}`) is strictly restricted to the `InternalTokenType.EXECUTOR_SERVICE` token of that job.
* Runner tokens exposed to user scripts cannot alter pinned tool versions.
* Validates `ActiveStepTokenValidator.isTerminalStatus()` to ensure completed jobs cannot have their version modified.

### 4. Scheduler Reconciliation Gateway (`SchedulerReconciliationAccessService`)
* Triggering scheduler sweeps (`GET` / `POST /admin/v1/scheduler/reconciliation`) requires a user belonging to the configured `instanceOwner` group.
* Every internal token is denied, `EXECUTOR_SERVICE` included: it is the identity of one job, and this endpoint acts on the jobs of every organization.

### 5. Executor Service Scope (`ExecutorServiceScope`, GHSA-jh8m-j8wq-fx4j)
The executor daemon has no identity of its own on the API. Every request it sends carries a one-minute token for the job the request is about:

* **Executor side**: `WorkspaceSecurity.generateServiceToken(minutes, organizationId, jobId, stepId)` (a `jobId` is required). `ApiRequestScope` finds the job of a request in its path (`/organization/{id}/job/{id}[/step/{id}]`, `/context/v1/{id}`, `/logs/{id}/...`), in a job set around the call (`callForJob`, used for `POST /logs`), or in the job the thread runs (`JobContextHolder`, used for the workspace and history requests). A request for no job is not sent.
* **API side**: `ExecutorServiceScope` loads the job the token names and answers `coversJob`, `coversJobUpdate`, `coversWorkspace`, `coversOrganization`, `coversWorkspaceInOrganization` (one lookup for a request that names both) and `coversStepUpdate`. The workspace and the organization come from the job row, never from the token; an `organizationId` claim, when present, must match.
* **What it does not grant**: nothing through the Terraform CLI API beyond reading the workspace, its tags and the state of its job (`RemoteTfeService` no longer lets it queue, approve or manage), no notification, VCS discovery or scheduler administration endpoints, and no decision on a run (see `JobApprovalHook` below).
* **Terraform CLI API and internal tokens**: no internal token uploads a state version (`createWorkspaceState`): a run keeps its state through the backend of the executor or `/tfstate/v1`, where `StateService.isStepWriteAuthorized` refuses a plan step. No internal token lists the projects of an organization, and `listTagBindings` answers for the workspace of the token's job only (`validateUserViewWorkspace`).
* **Upgrade order**: an executor from before this change sends tokens without a job, which the API now refuses. Upgrade executors before, or together with, the API.

### 6. Decisions on a Run (`JobApprovalHook`)
* An internal token may move a job only between the statuses of a run that is executing: from `pending`, `approved`, `queue` or `running` to `running`, `pending`, `completed`, `failed` or `waitingApproval`. Moving it to `approved`, `rejected` or `cancelled`, or out of `waitingApproval`, `rejected` or a finished status, is refused with 403, whatever the field permission allows. (Reporting a waiting job `pending` would send its apply to an executor past the approval and the policy checks.)
* `Job.approvalTeam` and `Job.terraformPlan` are written by the executor daemon (and super services) only: neither a user nor the runner token can name the approvers of a run or point the apply at another plan.
* The executor daemon writes these and every other field of a job only while the job is executing (`executor service manage job`). A token that is still valid when the job waits for approval or is finished cannot change what is being reviewed or what was run.

### 7. Executor-Owned Context Entries (`ContextController.EXECUTOR_OWNED_KEYS`)
* A runner token shares the job context with the executor (scripts use it to pass data between steps, to render `terrakubeUI` and to save `infracost`), but it cannot change `policyEvaluation`, `planStructuredOutput`, `planRenderedText`, `applyStructuredOutput`, `structuredOutputStatus`, `jobDiagnostics` or `terraformOutputs`: a full-document `POST` keeps their stored values, and a `/patch` that names one of them is refused with 403.
* `PolicyEvaluationService` records a policy evaluation only on a step of the job whose context names it.

---

## 6. Executor Runtime Hardening & Process Isolation

### 1. In-Process Sandboxing Anti-Pattern
In modern Java (Java 21+), `java.lang.SecurityManager` is permanently removed. In-process script sandboxes (e.g. Groovy `SecureASTCustomizer`) cannot prevent reflection attacks:
```groovy
// Bypasses AST denylists via reflection
Class.forName('java.lang.System').getMethod('getenv', [String.class] as Class[]).invoke(null, ['InternalSecret'])
```

### 2. Dynamic Linux PID Namespace Isolation (`ProcessLauncher`)
To prevent untrusted child processes (Terraform providers, Bash scripts, Groovy runners) from inspecting `/proc/$ppid/environ` to read the host JVM's environment, `ProcessLauncher` automatically detects Linux namespace capabilities and prefixes process execution with `unshare`:

```java
// ProcessLauncher.java
if (canExecute("unshare", "--map-root-user", "--user", "--pid", "--fork", "--mount-proc", "true")) {
    return List.of("unshare", "--map-root-user", "--user", "--pid", "--fork", "--mount-proc");
}
```
* **Security Effect**: The child process runs inside an isolated PID namespace with its own mounted `/proc`. The parent JVM PID does not exist inside the namespace, neutralizing procfs environment variable harvesting.

### 3. Environment Variable Sanitization
When spawning external processes, `ProcessLauncher.clearEnvironment()` wipes the process environment map, followed by `BashEngine` and `GroovyEngine` whitelisting ONLY safe system variables (`SAFE_SYSTEM_ENV`):
* **`SAFE_SYSTEM_ENV`**: `PATH`, `HOME`, `USER`, `SHELL`, `TMPDIR`, `LANG`, `LC_ALL`, `TERM`.
* **Stripped Secrets**: `InternalSecret`, database passwords, Redis passwords (`TerrakubeRedisPassword`), cloud provider root keys (`AwsTerraform*`, `AzureTerraform*`, `GcpTerraform*`).
* **Context Injections**: Injects only job-specific variables (`organizationId`, `workspaceId`, `jobId`, `stepId`, `terrakubeApi`) and a short-lived scoped `terrakubeToken` (5 minutes).

### 4. Ephemeral Secrets Lifecycle & Zero-Overwrite File Shredding
* **Startup Ingestion**: `ExecutorSecretEnvironmentPostProcessor` executes at startup (`Ordered.LOWEST_PRECEDENCE`), ingesting ephemeral secrets from `/etc/terrakube/secrets` into Spring's environment as `terrakubeEphemeralSecrets`.
* **In-Place File Shredding (`InternalSecretLoader.shredAndDeleteFile`)**:
  ```java
  try (RandomAccessFile raf = new RandomAccessFile(file, "rws")) {
      byte[] buffer = new byte[4096];
      Arrays.fill(buffer, (byte) 0);
      long remaining = length;
      raf.seek(0);
      while (remaining > 0) {
          int toWrite = (int) Math.min(remaining, buffer.length);
          raf.write(buffer, 0, toWrite);
          remaining -= toWrite;
      }
      raf.getFD().sync();
      raf.setLength(0);
  }
  file.delete();
  ```
  Overwrites file content across its entire length with zeroes, flushes to disk via `getFD().sync()`, truncates to 0 bytes, and deletes the file so secrets never linger on persistent storage.

### 5. Ephemeral Credential Lifetimes & Guaranteed Teardown
* **Terraform CLI Credentials (`~/.terraformrc`)**:
  - Minted with a 60-minute duration matching the job execution window.
  - Carries unique `jti = jobId-stepId`.
  - Cleaned up via `workspaceSecurity.cleanTerraformCredentials()` in the guaranteed `finally` block of `ExecutorJobImpl.java`.
* **HTTP Backend Credentials (`HttpTerraformStateImpl`)**:
  - Mints `TF_HTTP_PASSWORD` with `tokenTtlMinutes` (default `360`, tied to `ExecutorJobMaxDurationMinutes`).
* **Runner Tokens for Scripts**:
  - Groovy and Bash runners receive a scoped `terrakubeToken` with a **5-minute expiration** (`generateAccessToken(5, ...)`).

---

## 7. Registry Authorization & Service Token Patterns

1. **Authorization on Metadata & Tarball Downloads**:
   - `ModuleAuthorizationService`: Always validates module read permissions through `isAuthorized()` before returning module versions, archive downloads, or details. Return HTTP 403 when unauthorized.
2. **Service Token Configuration**:
   - The registry daemon generates tokens using `RegistryTokenService` with `iss="TerrakubeInternal"` and `sub="TerrakubeInternal (REGISTRY)"`.
3. **Cross-Tenant Cache Isolation**:
   - In `ModuleInspectorService`, cache keys MUST include organization ID to prevent cross-tenant cache collisions across organizations.

---

## 8. Verification & Test Suite Reference

Always execute the following test suites after modifying authentication or authorization logic:

### API Token & Step Validator Tests (`api`)
```bash
mvn test -Dtest="InternalTokenSecurityTest,ActiveStepTokenValidatorTest" -pl api -am -Dsurefire.failIfNoSpecifiedTests=false
```
* **`InternalTokenSecurityTest`**: Verifies 5-tier classification, `IsExecutorService`, `IsRegistryService`, and sensitive credential checks (`ReadPrivateKey`, `ReadAccessToken`, `ReadGitHubAppInstallationToken`).
* **`ActiveStepTokenValidatorTest`**: Verifies compound `jti` parsing, step existence lookups, and immediate revocation on terminal step statuses.

### Executor Security & Isolation Tests (`executor`)
```bash
mvn test -Dtest="WorkspaceSecurityTest,InternalSecretLoaderTest,ExecutorSecretEnvironmentPostProcessorTest,ProcessLauncherSecurityTest,GroovyEngineSecurityTest" -pl executor -am -Dsurefire.failIfNoSpecifiedTests=false
```
* **`WorkspaceSecurityTest`**: Verifies JWT claim construction (`jti = jobId-stepId`, `workspaceId`, `organizationId`).
* **`InternalSecretLoaderTest`**: Verifies directory ingestion and in-place zero-overwrite file shredding.
* **`ExecutorSecretEnvironmentPostProcessorTest`**: Verifies Spring environment injection and precedence.
* **`ProcessLauncherSecurityTest`**: Verifies environment clearing and Linux PID namespace isolation against `/proc/$ppid/environ` harvesting.
* **`GroovyEngineSecurityTest`**: Verifies out-of-process JVM execution and resistance to reflection attacks.
