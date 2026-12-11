# Implementation Plan: Custom Provider Upload to the Private Registry

**Branch**: `001-custom-provider-upload` (name only; no branch has been created) | **Date**: 2026-12-10 | **Spec**: [spec.md](spec.md)

**Input**: Feature specification from `/specs/001-custom-provider-upload/spec.md`

## Summary

Teams upload the release files of a provider they built (platform packages, checksums file, signature) and its documentation. Terrakube stores them, verifies them, and serves them to Terraform and OpenTofu.

The approach, decided in [research.md](research.md):

- **Publish through the API.** A new controller in `api` takes one release file per `PUT`, named as release tooling names it. It checks the "manage providers" permission, verifies the signature of the checksums file against the organization's registered signing keys, verifies each package against the checksums file, and writes verified files to the storage the registry reads.
- **Serve through the registry.** For a hosted provider the registry answers the standard protocol with relative, ticketed URLs to a new file endpoint, because the CLIs send no credentials when they fetch packages, checksums, and signatures. The endpoint needs only the ticket and makes no lookup.
- **Rows as proof.** A platform row exists only when its package is stored and verified. Elide permission checks stop every client from creating or altering such rows; only the publish service writes them.
- **Documentation in the database.** A zip of the documentation directory is parsed by the API into one navigation row and one row per page, read through Elide, and rendered in the UI with the existing sanitized Markdown pipeline.

## Technical Context

**Language/Version**: Java 25 (`api`, `registry`), TypeScript 6 with React 19 (`ui`, Node 26)

**Primary Dependencies**: Spring Boot 4.2, Elide (JSON:API and GraphQL), Liquibase, Quartz, Hibernate; antd 6, `react-markdown` 10 with `remark-gfm`, `rehype-raw`, `rehype-sanitize`. One new dependency: `org.bouncycastle:bcpg-jdk18on` in `api`, at the version of the `bcpkix` artifact already used (1.87).

**Storage**: PostgreSQL (also the other databases the Liquibase changelogs support) for metadata and documentation; the existing object storage (AWS S3, Azure Blob, GCS, local) for release files, shared by `api` and `registry`

**Testing**: JUnit 5 with Mockito, Spring Boot integration tests, WireMock and RestAssured (`registry`), Testcontainers PostgreSQL for `ResourceModelExportTest`; Jest 30 with React Testing Library (`ui`); manual end-to-end run in [quickstart.md](quickstart.md)

**Target Platform**: Linux containers (Kubernetes or Docker Compose); browsers for the UI; Terraform and OpenTofu CLIs as clients

**Project Type**: Web application with several backend services (`api`, `registry`, `executor`) and a single-page UI

**Performance Goals**: a ten-platform release published by a pipeline in under 10 minutes (SC-002); a documentation page opened in under 2 seconds with 500 pages (SC-010)

**Constraints**: packages up to 500 MiB (SC-006) spooled to disk, never held in memory, in `api` on upload and in `registry` on download; no storage or network call inside a database transaction; download URLs must work without credentials and expire (FR-019); every supported storage type (FR-029)

**Scale/Scope**: about 5 to 20 platforms per version, tens of versions per provider, up to 2000 documentation pages per version; 4 new entities, 3 changed entities, 1 new API controller, 1 new registry endpoint, 3 new or changed UI screens

## Constitution Check

*GATE: Must pass before Phase 0 research. Re-check after Phase 1 design.*

`.specify/memory/constitution.md` is still the unfilled template, so it defines no gates. The project rules in `CLAUDE.md` are used as the gates instead.

| Gate (CLAUDE.md section) | Design | Status |
|---|---|---|
| §1 Elide conventions: entities under `io.terrakube.api.rs`, UUID ids, explicit permissions; entity reads and CRUD through Elide only | New entities follow the conventions. All reads, provider and signing key CRUD, status changes, and deletes go through Elide. The new controller transfers file content and creates version and platform rows as a result of a verified upload; it lists and reads nothing. See Complexity Tracking. | Pass, with one justified exception |
| §2 Liquibase: every entity change has a migration, registered in `changelog.xml`; generated UI model regenerated | One changelog file, `changelog-2.35.0-provider-hosting.xml`; `resource-model.json` and `apiResources.ts` regenerated and committed | Pass |
| §5 HTTP client conventions | No new `WebClient`. The registry gains one Feign client to the API, built like its existing ones (`TokenStatusClient`, `RegistryVcsClient`). | Pass |
| §8 payload columns are plain `@Column` text, never `@Lob`; network calls outside transactions | Followed for armor, checksums, navigation, and page content; storage writes and deletes run outside transactions | Pass |
| §11 UI: ESLint, Prettier, TypeScript, tests | `yarn check` in the definition of done | Pass |
| §12 Security invariants: fail closed; classify internal tokens; no fallback secrets | The publish endpoint refuses every internal token and reads nothing before authorization. The ticket service refuses to work with a blank secret. Hosted version and platform rows cannot be created or altered through Elide, also not by the registry service or super service tokens. A hosted provider cannot be renamed or turned into an imported one. | Pass |
| §12 "unauthenticated endpoints must be completely stateless with zero DB queries and zero internal UUID exposure" | The file endpoint is public at the filter level and requires an HMAC ticket in the controller. Its path is the storage key, so it makes no API call and no lookup. The endpoint itself reveals no id: the ids are in the URL the caller presents, and that URL is given only by the authenticated `download` endpoint. Because those ids can end up in CLI debug logs, this is recorded as an interpretation of the rule. See Complexity Tracking. | Pass, by interpretation |
| §15 Internal token architecture | No new token type. The registry service token gets read access to signing keys only. | Pass |

**Post-design re-check (after Phase 1)**: the design was reviewed independently after Phase 1 and revised. The file endpoint first resolved ids through the API after the ticket check; that broke the stateless rule and was replaced by an id-based path. Restrictions on hosted rows moved from lifecycle hooks to permission checks, and now also cover `Provider.name`, `imported`, and `registryNamespace`. No further exception remains.

## Project Structure

### Documentation (this feature)

```text
specs/001-custom-provider-upload/
├── plan.md                         # This file
├── spec.md                         # Feature specification
├── research.md                     # Phase 0: findings and decisions
├── data-model.md                   # Phase 1: entities, storage objects, rules
├── quickstart.md                   # Phase 1: end-to-end validation guide
├── contracts/
│   ├── publish-api.md              # API upload endpoints
│   ├── registry-protocol.md        # Registry responses and the file endpoint
│   └── json-api-resources.md       # Elide resources, UI routes, rendering rules
├── checklists/requirements.md      # Spec quality checklist
└── tasks.md                        # Phase 2 (/speckit-tasks; not created here)
```

### Source Code (repository root)

```text
api/
├── pom.xml                                                  # + bcpg-jdk18on
├── src/main/java/io/terrakube/api/
│   ├── rs/provider/
│   │   ├── Provider.java                                    # + hosted, audit fields
│   │   ├── implementation/Version.java                      # + verified, signingKey, shasums, audit fields
│   │   ├── implementation/Implementation.java               # + sizeBytes, audit fields, nullable URL fields
│   │   ├── signingkey/ProviderSigningKey.java               # new
│   │   ├── documentation/ProviderDocumentation.java         # new
│   │   ├── documentation/ProviderDocumentationPage.java     # new
│   │   └── event/ProviderPublishEvent.java                  # new
│   ├── rs/Organization.java                                 # + providerSigningKey, providerPublishEvent
│   ├── rs/checks/provider/                                  # + "provider is not hosted" checks; signing key,
│   │                                                        #   documentation, and publish event checks
│   ├── rs/hooks/provider/                                   # ProviderManageHook (name, hosted, delete, events);
│   │                                                        #   new hooks: version delete, signing key,
│   │                                                        #   documentation delete, ProviderParentGuardHook
│   │                                                        #   (no re-parenting)
│   ├── repository/                                          # + repositories for the new entities
│   ├── plugin/provider/publish/                             # new package
│   │   ├── ProviderPublishController.java                   #   /provider/v1/...
│   │   ├── ProviderPublishAccess.java                       #   token class and permission check
│   │   ├── ProviderPublishService.java                      #   orchestration, locking, events
│   │   ├── ProviderPublishEventRecorder.java                #   writes provider_publish_event rows
│   │   ├── ReleaseFileName.java                             #   name → role, os, arch
│   │   ├── ChecksumsFile.java                               #   SHA256SUMS parser
│   │   ├── SignatureVerifier.java                           #   detached signature check
│   │   ├── SigningKeyParser.java                            #   armor → key id, fingerprint
│   │   ├── PackageInspector.java                            #   zip check
│   │   ├── ProviderDocumentationService.java                #   archive → pages, replace in one transaction
│   │   ├── ProviderPublishProperties.java                   #   limits
│   │   ├── ProviderPublishException.java                    #   status, code, detail, file
│   │   └── ProviderPublishExceptionHandler.java             #   renders the error body
│   ├── plugin/scheduler/provider/DeleteProviderStorageJob.java   # new, after DeleteStorageCacheJob
│   ├── plugin/scheduler/provider/ProviderRefresh{Job,Service}.java   # skip hosted providers
│   ├── plugin/storage/StorageTypeService.java               # + writeRegistryObject, registryObjectExists,
│   │                                                        #   deleteRegistryObjects
│   ├── plugin/storage/{aws,azure,gcp,local}/                # implement both
│   └── plugin/state/SizeLimitedInputStream.java             # made reusable by the new package
├── src/main/resources/application.properties                # + io.terrakube.provider.publish.*
├── src/main/resources/db/changelog/changelog.xml            # + include
├── src/main/resources/db/changelog/local/changelog-2.35.0-provider-hosting.xml   # new
└── src/test/java/io/terrakube/api/                          # unit and integration tests per class above

registry/
├── src/main/java/io/terrakube/registry/
│   ├── controller/ProviderWebServiceImpl.java               # hosted download response; + files endpoint
│   ├── controller/model/provider/                           # DTO changes if needed
│   ├── service/provider/RegistryProviderClient.java         # new Feign client with its own response classes
│   ├── configuration/TerrakubeClientConfiguration.java      # register the client
│   ├── service/provider/ProviderServiceImpl.java            # use the new client; hosted filtering
│   ├── service/module/ModuleDownloadTicketService.java      # + provider file ticket; refuse blank secret
│   └── configuration/authentication/dex/DexWebSecurityAdapter.java   # + permitAll matcher for files
└── src/test/java/io/terrakube/registry/                     # ProviderTests, file endpoint, ticket, Dex chain

ui/
├── src/domain/Providers/
│   ├── providerService.ts, types.ts                         # hosted, platforms, keys, docs, events, uploads
│   ├── releaseFiles.ts                                      # new: parse, validate, and order chosen release files
│   ├── ProviderDetails.tsx                                  # hosted view: versions table, actions, activity
│   ├── components/CreateProviderModal.tsx                   # new
│   ├── components/PublishVersionDrawer.tsx                  # new: file picker, per-file progress and result
│   ├── components/UploadDocumentationModal.tsx              # new
│   ├── docs/ProviderDocs.tsx                                # new: reader with navigation and version switch
│   ├── docs/DocsMarkdown.tsx                                # new: sanitized rendering, links, callouts, copy
│   ├── docs/docsNav.ts                                      # new: paths, link resolution, grouping
│   └── __tests__/
├── src/domain/Modules/Registry.tsx                          # "Publish provider" action, "Custom" label
├── src/domain/Settings/ProviderSigningKeys.tsx              # new settings tab
├── src/domain/Settings/Settings.tsx                         # register the tab
├── src/components/layout/AppSidebar/AppSidebar.tsx          # sidebar entry under "Security"
├── src/domain/Home/App.tsx                                  # routes
└── src/domain/generated/                                    # regenerated, not edited by hand

docs/
├── ops/registry-provider-publishing.md                      # new: build, sign, publish, consume, settings
├── ops/registry-provider-mirror.md                          # cross-reference
├── single-domain/route-table.yaml                           # + /provider/v1
└── README.md                                                # index entry
```

**Structure Decision**: The feature spans the three existing projects and adds no new one. Publishing logic lives in a new package `io.terrakube.api.plugin.provider.publish`; entities stay under `io.terrakube.api.rs.provider`; the registry gains one endpoint in its existing provider controller; the UI extends `ui/src/domain/Providers` and the settings area. `executor` is not changed: the token a run already carries is accepted by the registry for its organization.

## Delivery slices

Each slice maps to one user story and can be merged and demonstrated on its own. `/speckit-tasks` breaks them down.

| Slice | Story | Contents | Demonstrable result |
|---|---|---|---|
| 0. Foundation | all | Tests for research O6 and O7 first; Liquibase changelog; entity changes with cascades and permission checks; signing key entity, parser, hooks; storage methods on four backends; generated model | A signing key can be registered and listed through JSON:API; a hosted provider cannot be renamed or given rows through Elide |
| 1. Publish and install | US1 (P1) | Publish controller and service for the four file roles; registry hosted response, file endpoint, ticket; hosted filtering; "Custom" label in the provider lists | Quickstart steps 2 and 3 pass with `curl`, `terraform`, and `tofu` |
| 2. Pipeline | US2 (P2) | Idempotent repeats, concurrency locks, error codes, operations guide with the reference script | Quickstart steps 4 and 5 pass |
| 3. Manage in the UI | US3 (P3) | Create provider, publish drawer, versions table, signing key settings, delete hooks and storage cleanup job, events and activity | Quickstart step 7 passes in the browser |
| 4. Documentation | US4 (P3) | Documentation entities and service, upload endpoint, reader, rendering rules | Quickstart step 6 passes |

## Risks

| Risk | Effect | Mitigation |
|---|---|---|
| S3 client timeouts on large single-request writes (research O1) | Publishing large packages fails on S3 | Verified early in slice 1 with a 500 MiB package; own timeout or multipart upload for registry objects if needed |
| `api` and `registry` configured with different storage | Published files are not found by the registry | Stated as a requirement in the operations guide; quickstart step 3 fails fast and visibly |
| Elide updates the other side of a relationship when a row is deleted (research O6) | Deletes of hosted versions, platforms, or documentation are refused by the new permissions | Restrictions sit on attributes and on create, not on relationships; proven by a test through JSON:API and GraphQL before the restrictions are written |
| The state of the existing unique constraints is not confirmed (research O7) | Duplicate versions or platforms | Tested first; the row lock in the publish service orders competing writes regardless |
| `cascade = REMOVE` on `Provider.version` and `Version.implementation` applies to imported providers too | Deleting an imported provider in one request now succeeds where it failed | Intended; covered by a test; the UI helper that deletes children first keeps working |
| Dropping `NOT NULL` on `implementation` URL columns | Generated UI types become nullable | Hand-written provider types already treat them as strings from the server; hosted rows are rendered by a separate branch |
| Ingress body-size limits below 500 MiB | Uploads fail before reaching the API | Documented setting; quickstart O5 |

## Complexity Tracking

| Violation | Why Needed | Simpler Alternative Rejected Because |
|---|---|---|
| A Spring controller (`/provider/v1`) creates `version` and `implementation` rows, although CLAUDE.md §1 routes entity CRUD through Elide | The rows are the result of receiving and verifying a binary file. Elide cannot receive a 500 MiB body, and the row must not exist before the file is verified (FR-011). The controller reads and lists nothing; existing upload controllers in `api` work the same way. | Creating the rows through Elide first and uploading afterwards needs an "in progress" state that every reader must filter, and lets a client create rows for content that never arrives or never verifies. |
| The path of the unauthenticated file endpoint contains the ids of the organization, provider, and version (CLAUDE.md §12: "zero internal UUID exposure") | The path is the storage key, which lets the endpoint work with no lookup, as the same rule requires. The ids are handed only to callers the `download` endpoint has authorized, and an id is not a credential: every use needs a ticket bound to the exact path. | A name-based path needs a lookup by an unauthenticated endpoint. An opaque encrypted path hides the ids but adds a second secret-dependent format for no gain in access control. |
