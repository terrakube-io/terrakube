# Terrakube Architecture & Coding Rules

For a structural overview of modules, packages, the end-to-end run execution path, high-fan-in classes, and package coupling hotspots, see [docs/contributing/code-map.md](docs/contributing/code-map.md).

## 1. Elide API Entity Conventions (`io.terrakube.api.rs`)
* All JSON:API resources must be defined under `io.terrakube.api.rs` (or domain sub-packages in `api/src/main/java/io/terrakube/api/rs`).
* Every entity MUST have `@Include`, `@Entity(name = "...")`, Lombok `@Getter`/`@Setter`, and explicit Elide security permission annotations (`@ReadPermission`, `@CreatePermission`, `@UpdatePermission`, `@DeletePermission`).
* Primary key fields (`id`) MUST be typed `UUID` using `@JdbcTypeCode(Types.VARCHAR)` and `@GeneratedValue(strategy = GenerationType.UUID)`.
* All entity read, list, filter, sorting, and pagination queries MUST go through Elide's native GraphQL endpoint (`/graphql/api/v1`) or JSON:API endpoint (`/api/v1`).
* NEVER create custom Spring GraphQL controllers (`@Controller`, `@QueryMapping`) or manual JPA Criteria queries for entity CRUD, listing, or pagination. Spring GraphQL (`/graphql`, `/subscriptions`) is strictly reserved for WebSocket subscriptions.
* Guidelines: [.agents/skills/terrakube-elide-api/SKILL.md](.agents/skills/terrakube-elide-api/SKILL.md)

For MCP exposure, review the [Terrakube MCP skill](.agents/skills/terrakube-mcp/SKILL.md). Keep the read catalog and generated definitions synchronized with the exported model.

## 2. Liquibase Database Migrations Mandate
* NEVER modify a JPA `@Entity` field, table name, column definition, or relationship constraint without adding a corresponding Liquibase migration file.
* Migration files must be created in `api/src/main/resources/db/changelog/local/changelog-<version>-<feature>.xml`.
* Every new migration file MUST be registered in `api/src/main/resources/db/changelog/changelog.xml` using `<include file="/db/changelog/local/changelog-....xml"/>`.
* When adding a `boolean` column to an existing table (especially when mapped to a primitive `boolean` field on a JPA/Elide entity), ALWAYS use the 3-step pattern: `<addColumn>` with `defaultValueBoolean`, an explicit `<update>` backfilling `WHERE <column> IS NULL`, and `<addNotNullConstraint>`.
* NEVER edit a Liquibase changeset that has already shipped in a release or beta tag (breaks Liquibase MD5 checksum validation); create a new idempotent fixup migration file instead.
* Whenever an Elide `@Entity` or Liquibase schema migration changes, regenerate `ui/src/domain/generated/resource-model.json` using `ResourceModelExportTest`, then `ui/src/domain/generated/apiResources.ts` and `apiPaths.ts` with `yarn api-types:generate` in `ui`, and commit all three (see [.agents/skills/terrakube-elide-api/SKILL.md](.agents/skills/terrakube-elide-api/SKILL.md)).

## 3. Ephemeral Executor (`io.terrakube.api.plugin.scheduler.job.tcl.executor.ephemeral`)
* The Ephemeral Executor builds Kubernetes `batch/v1` Jobs via Fabric8 Kubernetes client and Server-Side Apply.
* Extending or modifying ephemeral executor capabilities must follow:
  - Guidelines: [.agents/skills/terrakube-ephemeral-executor/SKILL.md](.agents/skills/terrakube-ephemeral-executor/SKILL.md)

## 4. Structured Output (Plan, Apply & Destroy)
* Structured output generation, real-time JSON streaming, post-hoc state resolution, cloud storage spool recovery, and sensitivity sanitization for Plan, Apply, and Destroy operations are managed in `io.terrakube.executor.service.terraform` and `io.terrakube.api.plugin.context`.
* Guidelines: [.agents/skills/terrakube-structured-output/SKILL.md](.agents/skills/terrakube-structured-output/SKILL.md)

## 5. External HTTP Client & WebClient Conventions
* Singleton services that inject `WebClient.Builder` MUST call `.clone()` before applying per-request mutations (`.defaultHeader(...)`, `.defaultHeaders(...)`, `.filter(...)`, `.baseUrl(...)`, `.clientConnector(...)`).
* Static clients must be built once in the constructor and stored as immutable `private final WebClient webClient`.
* In `api`, pair `WebClient.Builder.clone()` with `io.terrakube.api.plugin.http.ReactorNettyWebClientFactory` and Reactor `.timeout(...)` deadlines where needed.
* Guidelines: [.agents/rules/http-client-conventions.md](.agents/rules/http-client-conventions.md)

## 6. Job Processing, FIFO Queue & Distributed Locking (`io.terrakube.api.plugin.scheduler`)
* Job dispatching, two-tier queueing (per-workspace serialization and a FIFO queue per executor target, `SchedulerReconciliationPerTargetFifoEnabled`), and distributed locking are orchestrated in `io.terrakube.api.plugin.scheduler`.
* Any new scheduler trigger or lifecycle hook MUST use `ExecutionLease` (`job-execution-lock:<jobId>`, 90s TTL, 30s renewal, token-checked Lua release) and fail closed if Redis is unreachable.
* FIFO admission queries MUST use the guarded executable variants (`isJobNextInDispatchOrderExecutableNotDeferred` / `isJobNextInDispatchOrderExecutable` / `findNextDispatchableExecutableNotDeferredJobId`) to prevent head-of-line blocking from jobs with no remaining executable steps.
* `ExecutorService.sendClaimed()` MUST claim `job-dispatch-claim:<jobId>:<stepId>` while holding the lease before submitting to an executor, and the lease MUST be released in `finally` right after dispatch (never held during Terraform execution).
* `DynamicCredentialsService.runPhase()` separates plan vs apply dynamic identities, and Vault logins are bounded via `WebClient` + Reactor `.timeout(...)`. Credential preparation must succeed before dispatch: terminal `DynamicCredentialsException` failures fail the job, while transient KMS failures become `DispatchRetryableException` and use the bounded dispatch retry policy. KMS public keys have a best-effort background warm-up on `ApplicationReadyEvent`, lazy fallback, and a 10-second failure cache, so KMS outages do not block readiness. Signing and JWKS wait up to 3 seconds for an in-flight lookup. Retryable JWKS failures return HTTP 503 with `Retry-After: 10`; permanent failures return HTTP 500 without a retry header. Both use `Cache-Control: no-store`, and key lookup failures are logged at their source without raw exception causes.
* Guidelines: [.agents/skills/terrakube-job-scheduler/SKILL.md](.agents/skills/terrakube-job-scheduler/SKILL.md)

## 7. OPA Policy Governance (`io.terrakube.api.plugin.policy`)
* Policy governance enforces guardrails via in-runner OPA evaluation on `plan.json` across three enforcement levels (`advisory`, `soft_mandatory`, `hard_mandatory`).
* Elide security check expressions for policies MUST use space-separated words without underscores (`team view policy set`, `team manage policy set`, `team override policy`, `team view policy exemption`, `team manage policy exemption`).
* Policy exemptions are scoped across three tiers (organization, project, workspace) and evaluated in-runner during policy execution by bypassing matching unexpired rule violations without altering blocking violations.
* Guidelines: [.agents/skills/terrakube-opa-policy-governance/SKILL.md](.agents/skills/terrakube-opa-policy-governance/SKILL.md)

## 8. Notification System & Webhook Outbox Architecture (`io.terrakube.api.plugin.notification`)
* All outbound notifications (Slack, Microsoft Teams, Webhooks) MUST use the Transactional Outbox pattern (`notification_outbox`).
* Network HTTP delivery calls MUST execute outside of database transactions to prevent connection pool exhaustion.
* Database fields storing payloads or errors (`payload`, `last_error`) MUST use plain `@Column` mapped to PostgreSQL `text`, NEVER `@Lob`.
* Entity relationships traversed via Elide GraphQL (such as `NotificationConfiguration.workspace`) MUST use `FetchType.EAGER` to prevent serialization of literal `"null"` proxy IDs.
* Destructive/mutating outbox operations invoked from Quartz jobs MUST be delegated to a dedicated Spring `@Service` bean (`NotificationOutboxTransactions`) because Quartz `Job` instances are not wrapped in Spring AOP transactional proxies.
* Destination URLs MUST be validated using `DestinationUrlValidator` to prevent SSRF attacks against internal network ranges.
* Signing secrets MUST remain write-only using `@ReadPermission(expression = "read notification signing secret")`.
* Guidelines: [.agents/skills/terrakube-notifications/SKILL.md](.agents/skills/terrakube-notifications/SKILL.md)

## 9. Local Devcontainer & Database Debugging (`terrakube.localhost` / `terrakube-api.localhost`)
* The local development environment uses Docker Compose (`.devcontainer`).
* Local services are accessible at `*.localhost` (e.g. `https://terrakube.localhost`, `https://terrakube-api.localhost`, `https://terrakube-registry.localhost`, `https://terrakube-dex.localhost/dex`) resolving to `127.0.0.1` without `/etc/hosts` modifications.
* PostgreSQL is accessible at `postgresql-service:5432` inside Docker networks and `localhost:5432` on the host (`terrakube` / `terrakubepassword` / `terrakubedb`).
* Guidelines: [.agents/skills/terrakube-devcontainer/SKILL.md](.agents/skills/terrakube-devcontainer/SKILL.md)

## 10. RBAC & Team Permission Architecture (`io.terrakube.api.rs.team`, `ProjectAccess`, `Access`)
* Terrakube implements a 3-tier RBAC model (`Team` at Organization level, `ProjectAccess` at Project level, and `Access` at Workspace level) evaluated via `RbacV2Service`.
* Predefined roles (`admin`, `write`, `plan`, `read`) supersede fine-grained boolean flags. The `custom` role (or null) falls back to evaluating individual boolean flags.
* Whenever creating or seeding `Team` records in Liquibase or tests, ALL 13 permission attributes (`role` + 12 boolean flags) MUST be populated:
  - `role`: `"admin"`, `"write"`, `"plan"`, `"read"`, or `"custom"`
  - `manage_state`, `manage_collection`, `manage_job`, `manage_workspace`, `manage_module`, `manage_provider`, `manage_vcs`, `manage_template`, `manage_policies`, `plan_job`, `approve_job`, `destroy_job`
* Administrative teams (e.g. `TERRAKUBE_ADMIN`) MUST have `role="admin"` and all boolean flags set to `true`.
* Job creation (`JobApprovalHook` `CREATE` -> must start `pending`), status transitions (`TeamApproveJob*`), `require_approve_to_apply`, and `restrict_apply_to_configured_branch` are enforced across Elide hooks/checks, `RemoteTfeService`, and webhook triggers.
* Guidelines: [.agents/skills/terrakube-rbac-permissions/SKILL.md](.agents/skills/terrakube-rbac-permissions/SKILL.md)

## 11. Terrakube UI (`ui/`)
* The Terrakube UI application is developed in `ui/` using `yarn`.
* CI enforces ESLint, Prettier, and TypeScript across all of `src` (`yarn lint:check`, `yarn format:check`, `yarn typecheck`); `yarn check` runs them plus the tests. Run `yarn lint` to auto-fix lint and formatting issues.
* Unused variables and imports MUST be eliminated to satisfy `@typescript-eslint/no-unused-vars`.
* Always use non-interactive Jest execution (`yarn test --watchAll=false` or `CI=true yarn test`) when running tests in automated environments.
* Guidelines: [.agents/skills/terrakube-ui/SKILL.md](.agents/skills/terrakube-ui/SKILL.md)

## 12. Security & Authorization Invariants
* In bootstrap mode the API owns deployment secrets and the binary digest inventory. Enforce job, step and source bindings at the gateway. Keep zero-secret workers free of legacy Secrets in both dispatch modes. See [operator checks](docs/ops/zero-secret-executor.md).
* All security-critical code across API and Executor modules must strictly adhere to the Security Invariants:
  - Fail closed by default on missing tickets, tokens, or security parameters (never allow missing input to bypass checks).
  - Classify all tokens via `InternalTokenClassifier` (`NOT_INTERNAL`, `WORKSPACE_EXECUTOR`, `EXECUTOR_SERVICE`, `REGISTRY_SERVICE`, `UNKNOWN_INTERNAL`).
  - Never grant blanket group membership (`isServiceMember` / `isMember`) or superuser status to any internal machine token.
  - Contextually scope `WORKSPACE_EXECUTOR` tokens: must strictly match target workspace/job/step UUIDs (`ExecutorReadJob`, `ExecutorReadJobStep`, `ExecutorReadHistory`, etc.) and must NEVER access cross-workspace state, private SSH keys, or VCS tokens. A runner token reads its job, its steps and its state history but never writes them: it is held by the code the step runs. (`History` writes are restricted to `EXECUTOR_SERVICE` and super services.)
  - Partition microservices with dedicated subjects (`EXECUTOR_SERVICE`, `REGISTRY_SERVICE`) and Elide checks (`IsExecutorService`, `IsRegistryService`).
  - Bind every `EXECUTOR_SERVICE` token to one job: the executor mints it per request with a `jobId` claim (`WorkspaceSecurity.generateServiceToken`, `ApiRequestScope`), and the API accepts it only for that job, its steps, its workspace and its organization (`ExecutorServiceScope`). Never mint or accept an executor token that names no job, and never treat `EXECUTOR_SERVICE` as an instance-wide identity.
  - Internal tokens report on a run and never decide on one: `JobApprovalHook` lets an internal token move a job only between the statuses of a run that is executing (from `pending`/`approved`/`queue`/`running` to `running`/`pending`/`completed`/`failed`/`waitingApproval`), never out of `waitingApproval` or `rejected` and never to `approved`. `Job` and `Step` are written by the executor daemon only, not by the runner token, and a `Job` only while it is executing (`executor service manage job`): not while it waits for approval or once it is finished.
  - Context entries the executor records (`policyEvaluation`, `planStructuredOutput`, `planRenderedText`, `applyStructuredOutput`, `structuredOutputStatus`, `jobDiagnostics`, `terraformOutputs`) are written by the executor daemon only; a runner token writes its own entries (`ContextController.EXECUTOR_OWNED_KEYS`).
  - Unauthenticated endpoints (e.g., CLI redirects) must be completely stateless with zero DB queries and zero internal UUID exposure.
  - Every JGit clone over SSH must verify the server's host key with `io.terrakube.common.ssh.VerifyingServerKeyDatabase` (built-in keys, `TerrakubeSshKnownHostsFile`, pins on first use in Redis; the registry only reads pins through `/internal/v1/ssh-host-key-pins`). Never install a `ServerKeyDatabase` that accepts any key (GHSA-rm8m-crfj-q73q).
  - Spawning dynamic scripts (Groovy, Bash) must execute out-of-process via child JVM/process runners with host secrets (`InternalSecret`, Redis passwords, cloud credentials) stripped.
  - Temporary credential files (`~/.terraformrc`) must use short-lived tokens with `jti` (revoked live via DB `Step` status or `pat`/`team_token` checks) and be purged in post-execution `finally` blocks.
  - Entity fields containing workflow YAML or execution logic (`Job.tcl`, `Schedule.tcl`) must use `@Exclude` to prevent external template injection.
  - Filters and sorts on a field with its own `@ReadPermission` are refused (`ProtectedFieldQueryGuard`, HTTP 400). Secret fields get their own `@ReadPermission`.
  - A filter crosses a relationship only to a to-one `id` (exact match or null), into a join in `ProtectedFieldQueryGuard.SAME_VISIBILITY`, or along a path in `EXACT_MATCH_PATHS`. A sort never crosses a relationship.
  - Guidelines: [.agents/rules/security-authorization.md](.agents/rules/security-authorization.md)

## 13. Workspace Dependency Graph & Run Triggers (`io.terrakube.api.rs.workspace.trigger`, `io.terrakube.api.plugin.scheduler.trigger`)
* Workspaces declare reactive upstream dependencies within an organization using `WorkspaceRunTrigger`.
* **Structural & Tenant Invariants**: Both source and destination workspaces (and any template override) MUST belong to the same Organization. Self-triggers are strictly forbidden at both application check and DB constraint levels (`chk_run_trigger_no_self`).
* **Asymmetric RBAC Permissions**:
  - Creating/updating triggers requires `canManage` on the destination workspace AND `canView` on the source workspace (`TeamManageWorkspaceTrigger`).
  - Deleting triggers requires `canManage` on the destination workspace ONLY (`TeamDeleteWorkspaceTrigger`).
  - Source and destination workspace relationship fields are immutable once set (`@UpdatePermission(expression = "user is a superuser")`).
* **Cycle Prevention**: All new or updated triggers MUST be validated for DAG acyclicity via `WorkspaceGraphValidationService` during Elide `PRECOMMIT`. Both enabled and disabled edges MUST be checked to prevent dormant cycles.
* **State Change Qualification**: Downstream runs MUST ONLY be dispatched if upstream steps completed a state-changing flow (`terraformApply`, `terraformDestroy`, `customScripts`) and produced a state delta (serial increase or MD5 change). Speculative plans and zero-change applies MUST NOT trigger downstream runs.
* **Transaction Isolation**: Downstream jobs MUST be persisted in independent transactions using `RunTriggerJobWriter` (`REQUIRES_NEW`) and committed before scheduling Quartz triggers to prevent worker visibility race conditions.
* Guidelines: [.agents/skills/terrakube-run-triggers/SKILL.md](.agents/skills/terrakube-run-triggers/SKILL.md)

## 14. Terrakube Templates & Workflow Language (TCL) (`io.terrakube.api.plugin.scheduler.job.tcl`)
* Workflow templates are defined in YAML (`flow: [...]`) and execute sequential steps (`terraformPlan`, `terraformApply` with optional `requireSavedPlan`, `terraformDestroy`, `customScripts`, `approval`, `policyEvaluation`).
* Commands execute using either `GROOVY` (isolated out-of-process JVM using `groovy-all` 6.0.0) or `BASH` (subshell).
* Groovy commands execute without ambient host secrets, receiving short-lived scoped JWT tokens and job context variables (`terrakubeApi`, `terrakubeToken`, `jobId`, `stepId`, `workingDirectory`, `terrakubeOutput`).
* Extensions in `.terrakube/toolsRepository` (e.g., `Context.groovy`) are automatically added to the Groovy classpath and enable sharing structured state and artifacts across steps via `/context/v1/${jobId}`.
* Cross-command state in Bash is persisted by appending key-value pairs to `$terrakubeEnv`.
* Guidelines: [.agents/skills/terrakube-templates/SKILL.md](.agents/skills/terrakube-templates/SKILL.md)

## 15. Internal Token Architecture & Microservice Access Controls (`io.terrakube.api.plugin.security.token`)
* Bootstrap credentials also carry a purpose and absolute execution deadline. Restrict refresh to active service tokens. State, registry, script and remote credentials have different consumers. Never expose service credentials to hooks or pass an API bearer to a signed URL.
* Tokens are classified into 5 discrete tiers (`NOT_INTERNAL`, `WORKSPACE_EXECUTOR`, `EXECUTOR_SERVICE`, `REGISTRY_SERVICE`, `UNKNOWN_INTERNAL`).
* Internal machine tokens are barred from user group membership and platform superuser status.
* Microservice permissions for Executor and Registry are partitioned using dedicated Elide checks (`IsExecutorService`, `IsRegistryService`), while `WORKSPACE_EXECUTOR` step tokens use UUID-scoped checks (`ExecutorReadJob`, `ExecutorReadJobStep`, `ExecutorReadHistory`).
* `EXECUTOR_SERVICE` tokens are scoped to the job in their `jobId` claim (`ExecutorServiceScope`): `IsExecutorService` compares the entity with that job, step updates additionally need the `stepId` claim (`ExecutorServiceManageJobStep`), and an executor token without a job reaches nothing.
* Groovy scripts execute out-of-process with scrubbed environments (`GroovyProcessRunner`), neutralizing reflection attacks.
* Sensitive entity fields are excluded from external Elide manipulation (`@Exclude` on `Job.tcl` and `Schedule.tcl`).
* Guidelines: [.agents/skills/terrakube-internal-tokens/SKILL.md](.agents/skills/terrakube-internal-tokens/SKILL.md)

## 16. Terraform CLI-Driven Workflow & Remote Execution (`/remote/tfe/v2/*`)
* Terrakube implements the HashiCorp Terraform Cloud / Enterprise Remote Execution protocol.
* CLI-supplied variables (`-var`, `--var`, `-var-file`) are parsed strictly as HCL literals via `CliRunVariables` and prioritized over workspace variables using `job.variables_as_arguments = true`.
* Guidelines: [.agents/skills/terrakube-cli-driven-workflow/SKILL.md](.agents/skills/terrakube-cli-driven-workflow/SKILL.md)

## 17. Release Branches & Patch Backports (`release/<major>.<minor>.X`)
* Maintenance release branches use `.X` notation (e.g., `release/2.34.X`). Semver strings (e.g., `2.34.0`) are immutable release tags.
* All patch backports must branch from and target `release/<major>.<minor>.X`.
* Cherry-picks must use `-x` to preserve commit origin traceability.
* Guidelines: [.agents/skills/terrakube-patch-release-backports/SKILL.md](.agents/skills/terrakube-patch-release-backports/SKILL.md)
