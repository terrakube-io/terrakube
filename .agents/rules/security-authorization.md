# Security & Authorization Invariants

All development across Terrakube API, Executor, and Client modules MUST strictly adhere to the following security invariants:

## 1. Fail Closed by Default (Zero Implicit Authorization)
* Every endpoint, service, or filter handling authorization MUST fail closed.
* If a security ticket, token, header, or query parameter (e.g., upload ticket, bearer token) is missing, empty, or malformed, the request MUST be immediately rejected with HTTP `401 Unauthorized` or `403 Forbidden`.
* NEVER use fallback default secrets (e.g., hardcoded fallback strings) when cryptographic secrets or signing keys are unconfigured. The service must throw an exception and fail to start or fail closed.
* Security validation toggles (such as `blockPrivateNetworks` for SSRF protection) MUST default to `true` (secure default).

## 2. Context-Aware Scoping for Internal Tokens (`TerrakubeInternal`)
* NEVER use blanket token issuer checks like:
  ```java
  // ANTI-PATTERN: DO NOT DO THIS
  if ("TerrakubeInternal".equals(jwt.getTokenAttributes().get("iss"))) {
      return true;
  }
  ```
* All tokens handled by Terrakube API MUST be classified using `InternalTokenClassifier` into `InternalTokenType`:
  - `NOT_INTERNAL`: Real user or federated identities. Only these tokens can evaluate user group claims or claim platform administrator/superuser roles.
  - `WORKSPACE_EXECUTOR`: Ephemeral step-runner tokens (`iss=TerrakubeInternal` with `workspaceId`). Effective groups MUST return an empty set (`[]`), superuser MUST return `false`, and access MUST be strictly constrained to matching entity UUIDs (`workspaceId`/`organizationId`/`jobId`) via `ExecutorReadJob`, `ExecutorReadJobStep`, `ExecutorReadHistory`, etc. A runner token is held by the code its step runs, so it reads its job, its steps and its state history but MUST NOT be able to write them (`History` writes are restricted to `EXECUTOR_SERVICE` and super services).
  - `EXECUTOR_SERVICE`: Backend Executor service daemon (`sub=TerrakubeInternal (EXECUTOR)`). Zero group membership, zero superuser status. Every token MUST name one job in its `jobId` claim and is authorized only for that job, its steps, its workspace and its organization (`ExecutorServiceScope`, `IsExecutorService`). A token that names no job reaches nothing; it is never an instance-wide identity.
  - `REGISTRY_SERVICE`: Backend Registry service daemon (`sub=TerrakubeInternal (REGISTRY)`). Zero group membership, zero superuser status. Authorized exclusively via `IsRegistryService`.
  - `UNKNOWN_INTERNAL`: Any internal token with unrecognized subject, or legacy `TerrakubeInternal (TOKEN)` without `workspaceId`. Fails closed with zero permissions.
* **Service Tokens:** Never grant global superuser status to machine tokens. Microservice interactions must be protected by dedicated Elide checks (`IsExecutorService`, `IsRegistryService`).
* **Executor Service Scope:** New code that accepts an `EXECUTOR_SERVICE` token MUST ask `ExecutorServiceScope` whether the token covers the job, workspace or organization of the request (`coversJob`, `coversWorkspace`, `coversOrganization`, `coversStepUpdate`), never whether the token merely is an executor token. On the executor, every call to the API goes out with `WorkspaceSecurity.generateServiceToken(minutes, organizationId, jobId, stepId)`; there is no token without a job.
* **Decisions on a run:** No internal token approves, rejects or cancels a run, or takes it out of `waitingApproval` or `rejected` (`JobApprovalHook` checks both the status a job leaves and the one it enters). Only the executor daemon, with the token of its own job, writes `Job` and `Step`; never add a runner-token check (`executor manage ...`) to their update permissions. It writes a `Job` only while the job is executing (`executor service manage job`, `ExecutorServiceScope.coversJobUpdate`): use that rule, not `user is an executor service`, for the update permission of a new `Job` field.
* **Terraform CLI API:** No internal token uploads a state version, lists the projects of an organization or reads the tags of a workspace other than its job's (`RemoteTfeService`). A new `/remote/tfe/v2` endpoint that writes MUST refuse internal tokens.
* **State history:** The executor daemon creates a `History` that names its job in `jobReference` and never updates one.
* **Job context:** The entries the executor records (`ContextController.EXECUTOR_OWNED_KEYS`: policy evaluation, structured plan/apply output, cost) MUST NOT be writable with a runner token. `PolicyEvaluationService` records an evaluation only on a step of the job whose context names it.
* **Elide pagination:** Do not add an `OperationCheck` to the read permission of an entity that is listed through a `FilterExpressionCheck` (`Workspace`): Elide then refuses to paginate it for everyone. Put the rule into the filter instead (`WorkspaceReadFilter` covers the executor tokens).

## 3. Stateless Public Endpoints & Anti-Harvesting Guardrails
* Unauthenticated endpoints (such as CLI browser redirect bridges under `/app/*`) MUST be purely stateless forwarders:
  1. MUST NOT execute database queries or repository lookups.
  2. MUST NOT disclose internal database UUIDs in URL paths, headers, or payloads.
  3. MUST NOT leak existence oracles (e.g., returning 404 for non-existent entities and 401/403 for existing ones).
* Public OAuth callbacks (`/callback/v1/vcs/{id}`) are the exception that must touch the database. They MUST accept a code only with a one-time `state` issued to a user who may manage that connection (`VcsOAuthStateService`, `POST /vcs/v1/{id}/oauth-state`). Without a valid state they MUST change nothing, and they MUST answer an unknown connection the same way as a bad state. Callback ids are not unique: resolve the path to every connection it could name and use the one whose state matches, never a single-row lookup. Connections that do not use OAuth (GitHub Apps, `AZURE_SP_MI`) get no state and are never connected through the callback.
* Error responses for unauthorized or invalid resource resolution in the UI MUST use unified error screens (e.g., HTTP 403 "Not Authorized or resource does not exist") to prevent enumerating valid tenant identifiers.

## 4. Child Process & Worker Environment Sanitization
* When spawning external processes (Terraform CLI, OpenTofu, bash scripts, Groovy runners, OPA engines) via `ProcessBuilder` or process launchers:
  1. Child processes MUST NOT inherit sensitive host environment variables.
  2. Spawning dynamic scripting engines (Groovy, Bash, Python) MUST execute out-of-process in an isolated child process rather than in-process sandboxers (e.g., AST customizers) which are vulnerable to reflection bypasses in modern Java.
  3. Explicitly sanitize or clear the process environment map (`clearEnvironment()`) before invocation, passing ONLY an explicit whitelist of safe system variables (`SAFE_SYSTEM_ENV`). Stripping signing secrets (`InternalSecret`, `secretKey`), database credentials, Redis passwords, and cloud provider root secrets is mandatory.
  4. Never inject administrative Spring beans or service clients (`TerrakubeClient`) into script bindings. All external communication must use short-lived, context-scoped tokens over HTTP.
  5. Untrusted job code (Terraform providers, external data sources, custom modules, Groovy/Bash scripts) must never be able to inspect host JVM environment variables or `/proc/$PID/environ`.

## 5. Ephemeral Credential Lifetimes & Guaranteed Teardown
* Tokens written to disk or container filesystems (such as `~/.terraformrc` credentials) MUST have short expirations strictly matching the job duration (e.g., 60 minutes or `jobTimeout`), NEVER long durations like 30 days.
* All generated JWTs MUST include a unique `jti` claim and support immediate revocation: `WORKSPACE_EXECUTOR` step tokens are verified live against the database `Step` row via `ActiveStepTokenValidator` (`stepRepository.findById` + `isTerminalStatus`), while PAT and team tokens are checked against active rows in `pat` and `team_token` (`DexAuthenticationManagerResolver.isTokenActive`).
* Credential files created during workspace setup MUST be scrubbed (overwritten and deleted) inside guaranteed `finally` teardown blocks upon job completion or failure.

## 6. Elide Resource & Field Protection (`@Exclude`)
* Any JPA `@Entity` field containing executable workflows, templates, or internal state machine data (e.g., `Job.tcl`, deprecated `Schedule.tcl`) MUST be annotated with `@Exclude` to prevent callers from modifying or injecting malicious payloads via Elide JSON:API or GraphQL endpoints.
* Elide security check expressions MUST use space-separated words without underscores (e.g. `user is an executor service`).
* `ProtectedFieldQueryGuard` refuses with HTTP 400 every filter or sort path that reaches a field with its own `@ReadPermission`. Give a new secret field its own `@ReadPermission`. Do not give one to a field that clients must filter or sort on.
* Elide restricts only the loaded collection in SQL. It checks a related row's read permission per row, after the query. So a filter may cross a relationship only in 3 ways: along to-one relationships to the related `id` (exact match or null), into a join in `ProtectedFieldQueryGuard.SAME_VISIBILITY`, or along a path in `EXACT_MATCH_PATHS` (exact match). A sort may not cross a relationship. `GuardedRsqlFilterDialect` checks filters as they are parsed, before Elide adds its permission filter.
* To let clients filter across a new relationship, add it to `SAME_VISIBILITY` only if every reader of the source row may read the related rows. Name the check that proves it. Otherwise add the exact path to `EXACT_MATCH_PATHS` and state why an exact match is acceptable. Add the path to `RelationshipFilterGuardTests.clientFilters`.

