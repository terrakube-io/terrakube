---

description: "Task list for custom provider upload to the private registry"
---

# Tasks: Custom Provider Upload to the Private Registry

**Input**: Design documents from `/specs/001-custom-provider-upload/`

**Prerequisites**: [plan.md](plan.md), [spec.md](spec.md), [research.md](research.md), [data-model.md](data-model.md), [contracts/](contracts/), [quickstart.md](quickstart.md)

**Tests**: Included. The plan requires two proofs before any restriction is written (research O6, O7), and [quickstart.md](quickstart.md) names the automated test classes. In each story, write the tests first and see them fail.

**Organization**: Tasks are grouped by user story so that each story can be implemented, tested, and delivered on its own.

## Format: `[ID] [P?] [Story] Description`

- **[P]**: Can run in parallel (different files, no dependency on an unfinished task)
- **[Story]**: The user story the task belongs to (US1 to US4)
- Field rules are not repeated here. A task that implements a field cites `data-model.md` and the `Entity.field` it implements; the rule is the one written there.

## Path Conventions

- `api/` : `api/src/main/java/io/terrakube/api/` (short: `API/`), tests in `api/src/test/java/io/terrakube/api/` (short: `API-T/`)
- `registry/` : `registry/src/main/java/io/terrakube/registry/` (short: `REG/`), tests in `registry/src/test/java/io/terrakube/registry/` (short: `REG-T/`)
- `ui/` : `ui/src/`
- Integration tests in `api` extend `ServerApplicationTests`, as `API-T/ProviderTests.java` does. Integration tests in `registry` extend `OpenRegistryApplicationTests`, as `REG-T/ProviderTests.java` does.

---

## Phase 1: Setup (Shared Infrastructure)

**Purpose**: Dependencies and settings that every later task uses

- [X] T001 Add `org.bouncycastle:bcpg-jdk18on` at version `${bouncy.castle}` to `api/pom.xml`, next to the existing `bcpkix-jdk18on` dependency
- [X] T002 [P] Create `API/plugin/provider/publish/ProviderPublishProperties.java` (prefix `io.terrakube.provider.publish`) and add its five settings with their environment variables and defaults from research D14 to `api/src/main/resources/application.properties`
- [X] T003 [P] Make `API/plugin/state/SizeLimitedInputStream.java` public so that other packages can use it; keep its behavior and its existing callers unchanged

---

## Phase 2: Foundational (Blocking Prerequisites)

**Purpose**: Schema, entities, permissions, signing keys, storage methods, and the two proofs the design depends on

**⚠️ CRITICAL**: No user story work can begin until this phase is complete

### Proof before schema

- [X] T004 Write `API-T/ProviderHostedConstraintTest.java` on PostgreSQL (Testcontainers, set up as in `API-T/schema/ResourceModelExportTest.java`): inserting a duplicate provider name in one organization, a duplicate version number in one provider, and a duplicate platform in one version must each be rejected. Record the result for research O7 in the test's class comment

### Schema and entities

- [X] T005 Create `api/src/main/resources/db/changelog/local/changelog-2.35.0-provider-hosting.xml` and include it at the end of `api/src/main/resources/db/changelog/changelog.xml`. Changesets: the new and changed columns of `provider`, `version`, and `implementation`; the tables `provider_signing_key` and `provider_publish_event` with their constraints and index; all exactly as in `data-model.md`. If T004 showed a missing unique constraint, add it under a new name behind preconditions "constraint does not exist" and "no duplicate rows" (research D10)
- [X] T006 Update `API/rs/provider/Provider.java`: extend `GenericAuditFields`; add `data-model.md` `Provider.hosted`; add `cascade = REMOVE` per `data-model.md` `Provider.version`
- [X] T007 [P] Update `API/rs/provider/implementation/Version.java`: extend `GenericAuditFields`; add `data-model.md` `Version.verified`, `Version.signingKey`, `Version.shasums`, `Version.shasumsSignature`; add `cascade = REMOVE` per `data-model.md` `Version.implementation`
- [X] T008 [P] Update `API/rs/provider/implementation/Implementation.java`: extend `GenericAuditFields`; add `data-model.md` `Implementation.sizeBytes`; make nullable per `data-model.md` `Implementation.downloadUrl`, `Implementation.shasumsUrl`, `Implementation.shasumsSignatureUrl`, `Implementation.keyId`, `Implementation.trustSignature`, `Implementation.source`, `Implementation.sourceUrl`
- [X] T009 [P] Create `API/rs/provider/signingkey/ProviderSigningKey.java` and `API/repository/ProviderSigningKeyRepository.java` with `data-model.md` `ProviderSigningKey.id`, `ProviderSigningKey.asciiArmor`, `ProviderSigningKey.keyId`, `ProviderSigningKey.fingerprint`, `ProviderSigningKey.algorithm`, `ProviderSigningKey.identity`, `ProviderSigningKey.expiresDate`, `ProviderSigningKey.description`, `ProviderSigningKey.organization`, and the audit fields. Follow `API/rs/ssh/Ssh.java` for structure
- [X] T010 [P] Create `API/rs/provider/event/ProviderPublishEvent.java`, `API/repository/ProviderPublishEventRepository.java`, and `API/plugin/provider/publish/ProviderPublishEventRecorder.java` (a Spring service that inserts one event with the current actor) with `data-model.md` `ProviderPublishEvent.id`, `ProviderPublishEvent.organization`, `ProviderPublishEvent.action`, `ProviderPublishEvent.providerName`, `ProviderPublishEvent.versionNumber`, `ProviderPublishEvent.detail`, `ProviderPublishEvent.actor`, `ProviderPublishEvent.createdDate`
- [X] T011 Add the relationships `providerSigningKey` and `providerPublishEvent` to `API/rs/Organization.java`, declared like `provider` and `ssh` (depends on T009, T010)

### Proof before restrictions

- [X] T012 Write `API-T/ProviderHostedDeleteTest.java` (research O6): with the cascades of T006 and T007 and no new restriction yet, deleting through JSON:API and through GraphQL must succeed for a version that has platforms, for a provider that has versions, and for a single platform. If a delete fails because Elide updates the other side of a relationship, record what failed in the class comment and adjust T013 and T020 to it before continuing

### Permissions and hooks

- [X] T013 Create the checks `ProviderIsNotHosted`, `VersionProviderIsNotHosted`, and `ImplementationProviderIsNotHosted` in `API/rs/checks/provider/` and apply them in `Provider.java`, `Version.java`, and `Implementation.java` as research D3 and `contracts/json-api-resources.md` state: `data-model.md` `Provider.hosted` never updatable; `data-model.md` `Provider.name`, `Provider.imported`, `Provider.registryNamespace` not updatable when hosted; create of `version` and `implementation` refused when hosted; of the `Version` attributes only `status`, `deprecationMessage`, `protocols` updatable when hosted; every `Implementation` attribute not updatable when hosted; `Implementation` delete for managers only when hosted. Leave relationship fields updatable
- [X] T014 [P] Create the checks `TeamViewProviderSigningKey`, `TeamManageProviderSigningKey`, and `TeamViewProviderPublishEvent` in `API/rs/checks/provider/` (rule names from `contracts/json-api-resources.md`) and apply them to `ProviderSigningKey.java` and `ProviderPublishEvent.java`; the signing key read permission also admits the registry service
- [X] T015 [P] Write `API-T/plugin/provider/publish/ProviderSigningKeyParserTest.java`: an RSA public key yields key id, fingerprint, algorithm, identity, and expiry; a private key block, two key rings, non-key text, an oversized armor, and an unsupported algorithm are each refused with a distinct reason (research D6)
- [X] T016 Implement `API/plugin/provider/publish/SigningKeyParser.java` with BouncyCastle to make T015 pass; it produces the values for `data-model.md` `ProviderSigningKey.keyId`, `ProviderSigningKey.fingerprint`, `ProviderSigningKey.algorithm`, `ProviderSigningKey.identity`, `ProviderSigningKey.expiresDate`
- [X] T017 [P] Create `API/rs/hooks/provider/ProviderSigningKeyManageHook.java` and bind it in `ProviderSigningKey.java`: on create, parse the armor with `SigningKeyParser`, set the derived fields, refuse a duplicate key id in the organization, record `signing_key_added`; on delete, refuse while a version refers to the key and name those versions (FR-014), otherwise record `signing_key_deleted`
- [X] T018 [P] Extend `API/rs/hooks/provider/ProviderManageHook.java`: on create, refuse a name that already exists in the organization (compared without case); for a hosted provider enforce the name rule of research D15, refuse `hosted` together with `imported`, and record `provider_created`
- [X] T019 [P] Make `API/plugin/scheduler/provider/ProviderRefreshService.java` and `ProviderRefreshJob.java` skip providers with `hosted = true`, and add cases for it to `API-T/plugin/scheduler/provider/ProviderRefreshJobTest.java`
- [X] T020 [P] Create `API/rs/hooks/provider/ProviderParentGuardHook.java` and bind it to the `provider` field of `Version.java` and the `version` field of `Implementation.java`: refuse changing the parent from one row to another, allow clearing it (research D3)
- [X] T021 Write `API-T/ProviderHostedPermissionTest.java`: through JSON:API and GraphQL, for a manager, a registry-service token, and a super-service token, creating a `version` or `implementation` under a hosted provider is refused; updating a hosted `implementation` attribute is refused; renaming a hosted provider or setting `imported` or `registryNamespace` is refused and schedules no refresh; `hosted` cannot be changed; the same requests still succeed for a provider that is not hosted; the deletes of T012 still succeed Also for `ProviderManageHook` (T018): a second provider with the same name in any letter case is refused with a readable message; a hosted provider with a name that breaks the rule of research D15 is refused; `hosted` together with `imported` is refused; creating a hosted provider records `provider_created`
- [X] T022 [P] Write `API-T/ProviderSigningKeyTest.java`: a manager registers, lists, describes, and deletes a key through JSON:API; a member without "manage providers" can read and cannot write; a private key is refused with a message that says so; a key in use cannot be deleted and the message names the version

### Storage

- [X] T023 Add `writeRegistryObject(String key, Path file, String contentType)`, `registryObjectExists(String key)`, and `deleteRegistryObjects(String keyPrefix)` to `API/plugin/storage/StorageTypeService.java` and implement them in `API/plugin/storage/aws/AwsStorageTypeServiceImpl.java`, `azure/AzureStorageTypeServiceImpl.java`, `gcp/GcpStorageTypeServiceImpl.java`, and `local/LocalStorageTypeServiceImpl.java`, writing to the location the registry's `readObject(key)` reads (research D7): bucket root for AWS and GCP, container `registry` for Azure, `~/.terraform-spring-boot/local/` for local. The local implementation must refuse a key that escapes its base directory
- [X] T024 [P] Add tests for the three methods to the existing storage test packages `API-T/plugin/storage/aws/`, `azure/`, `gcp/`, and `local/`, in the style of the tests already there

### Generated model

- [X] T025 Regenerate `ui/src/domain/generated/resource-model.json` with `ResourceModelExportTest` (`-Dapi.model.update=true`) and `ui/src/domain/generated/apiResources.ts` with `yarn api-types:generate`; run `yarn api-types:test`

**Checkpoint**: A signing key can be registered and listed through JSON:API. A hosted provider can be created, cannot be renamed, and cannot be given rows through Elide.

---

## Phase 3: User Story 1 - Publish a custom provider release and install it (Priority: P1) 🎯 MVP

**Goal**: A manager uploads the checksums file, its signature, and platform packages of a version; Terraform and OpenTofu install it with a normal `init`, in a workspace and on a member's machine.

**Independent Test**: [quickstart.md](quickstart.md) steps 1 to 3: build a two-platform test release, publish 1.0.0 with `curl`, then `terraform init && terraform plan` and `tofu init && tofu plan` install it with nothing outside Terrakube contacted for the provider.

### Tests for User Story 1 ⚠️ write first, see them fail

- [X] T026 [P] [US1] Write `API-T/plugin/provider/publish/ProviderPublishReleaseFileNameTest.java`: each of the four standard names maps to its role, `os`, and `arch`; a name for another provider or version, an unknown `os` or `arch`, path characters, and any other name are refused (research D15, F5) The known `os` and `arch` values are the two lists in research D15
- [X] T027 [P] [US1] Write `API-T/plugin/provider/publish/ProviderPublishChecksumsFileTest.java`: `sha256sum` output parses to entries; a malformed line, a duplicate file name, a hash that is not 64 hex characters, and an empty file are refused; lookup by file name is case-sensitive
- [X] T028 [P] [US1] Write `API-T/plugin/provider/publish/ProviderPublishSignatureVerifierTest.java` with keys generated in the test: a binary signature by the primary key and by a signing subkey verifies and returns the key id; a signature by an unregistered key is refused and the reason names its key id; a signature over other content is refused; an ASCII-armored signature is refused with its own reason With two keys registered in the organization, a signature by either one verifies and returns that key's id
- [X] T029 [P] [US1] Write `API-T/plugin/provider/publish/ProviderPublishPackageInspectorTest.java`: a zip that holds `terraform-provider-{name}_v{version}` passes; a file that is not a zip, a zip without such an entry, and a zip for another provider name are refused
- [X] T030 [US1] Write `API-T/ProviderPublishControllerTest.java`: the flow checksums file, signature, manifest, package returns the statuses, `result`, and `versionState` values of `contracts/publish-api.md`; the version row gets `verified`, the signing key, and `protocols` from the manifest; the platform row gets file name, checksum, and size; the files are in storage under the key of research D7. Refusals: no token `401`; a member without "manage providers" `403`; each internal token type `403`; unknown provider `404`; provider that is not hosted `409 provider_not_hosted`; signature before checksums file and package before signature `409 checksums_required`; wrong checksum `422 checksum_mismatch`; file missing from the checksums file `422 not_in_checksums`; unknown platform `400 unknown_platform` before the body is read; `Content-Length` over the limit `413 file_too_large`; nothing is stored after any refusal A body that ends before `Content-Length` bytes have arrived (a dropped connection) is refused, stores nothing, and the same upload then succeeds
- [X] T031 [P] [US1] Add to (or create) `REG-T/service/module/ModuleDownloadTicketServiceTest.java`: a provider file ticket validates only for its exact path, fails after expiry, fails for a module or mirror path, and the service refuses to issue or accept any ticket when the internal secret is blank
- [X] T032 [P] [US1] Write `REG-T/service/provider/ProviderServiceImplHostedTest.java` with a stubbed `RegistryProviderClient`: for a hosted provider a version is listed only when it is verified, has a platform, and is not removed; the file information carries file name, checksum, ids, and the signing key; a provider that is not hosted behaves as before A deprecated version of a hosted provider is listed and appears in `warnings` with its message
- [X] T033 [P] [US1] Write `REG-T/ProviderFileEndpointTest.java` on local storage: the `download` response for a hosted provider has the three relative URLs, `signing_keys`, and `Cache-Control: no-store` of `contracts/registry-protocol.md`; each URL resolves to the files endpoint and returns the stored bytes; without a ticket, with the ticket of another file, or with an expired ticket the endpoint returns `403` and does not read storage; a path with a non-UUID id or a non-standard file name returns `404`; a missing object returns `404`
- [X] T034 [P] [US1] Write `REG-T/ProviderFileDexSecurityTest.java`, modeled on `REG-T/ProviderMirrorDexSecurityTests.java`: with Dex authentication the files endpoint is reachable without a bearer token and the `versions` and `download` endpoints return `401` without one With `ModuleAuthorizationService` denying the organization (as in `REG-T/controller/ProviderMirrorSecurityTest.java`), `versions` and `download` of a hosted provider return `403` and no ticket is created

### Implementation for User Story 1 (API)

- [X] T035 [P] [US1] Implement `API/plugin/provider/publish/ReleaseFileName.java` to make T026 pass
- [X] T036 [P] [US1] Implement `API/plugin/provider/publish/ChecksumsFile.java` to make T027 pass
- [X] T037 [P] [US1] Implement `API/plugin/provider/publish/SignatureVerifier.java` with BouncyCastle to make T028 pass
- [X] T038 [P] [US1] Implement `API/plugin/provider/publish/PackageInspector.java` to make T029 pass; it reads the archive from the spooled file, never from memory
- [X] T039 [P] [US1] Create `API/plugin/provider/publish/ProviderPublishException.java` (status, code, detail, file) and `ProviderPublishExceptionHandler.java`, which renders the error body of `contracts/publish-api.md` for the publish controller only
- [X] T040 [US1] Implement `API/plugin/provider/publish/ProviderPublishAccess.java`: classify the token with `InternalTokenClassifier` and refuse every internal type; resolve the organization by name; require `RbacService.canManageProvider` through `MembershipService.checkTeamPermission`; fail closed on anything missing (`contracts/publish-api.md`, Common rules)
- [X] T041 [US1] Implement `API/plugin/provider/publish/ProviderPublishService.java` for the four roles in the order of research D5: create the draft version on the checksums file and set `data-model.md` `Version.shasums`; verify the signature on arrival, then set `data-model.md` `Version.verified`, `Version.signingKey`, `Version.shasumsSignature` and write both files to storage; set `protocols` from a manifest that matches its entry; for a package, spool with `UploadSpool` and `SizeLimitedInputStream` while hashing, check entry, checksum, and archive, write to storage, then insert the platform row with `data-model.md` `Implementation.sizeBytes` and null URL and key fields. Storage calls run outside database transactions. Record `version_verified` and `platform_published` events. Delete the spooled file in `finally`
- [X] T042 [US1] Implement `PUT /provider/v1/organization/{organization}/provider/{provider}/version/{version}/file/{filename}` in `API/plugin/provider/publish/ProviderPublishController.java` per `contracts/publish-api.md`: validate path values and `Content-Length` before reading the body, call `ProviderPublishAccess`, then the service; add `/provider/v1` to `docs/single-domain/route-table.yaml` so that `API-T/RouteTableDriftTests.java` passes

### Implementation for User Story 1 (registry)

- [X] T043 [P] [US1] Create `REG/service/provider/RegistryProviderClient.java` (Feign, GraphQL `POST /graphql/api/v1`) with its own response classes for provider `id`, `hosted`, version `id`, `verified`, `status`, `protocols`, platforms, and the signing key; register it in `REG/configuration/TerrakubeClientConfiguration.java` like `RegistryVcsClient`, with the internal token interceptor (research D13, F17)
- [X] T044 [P] [US1] Add `createProviderFileTicket` and `validateProviderFileTicket` to `REG/service/module/ModuleDownloadTicketService.java` with the path format of `contracts/registry-protocol.md`, and make the service refuse to issue or accept tickets when the internal secret is blank
- [X] T045 [US1] Move the three provider queries of `REG/service/provider/ProviderServiceImpl.java` to `RegistryProviderClient`, add the new fields to the queries, and apply the hosted rules of `contracts/registry-protocol.md` (which versions and platforms are listed; file information without URLs for a hosted provider). Keep the cache names and the behavior for providers that are not hosted (depends on T043)
- [X] T046 [US1] In `REG/controller/ProviderWebServiceImpl.java`: for a hosted provider build the `download` response with three ticketed relative URLs and the version's signing key, sent with `Cache-Control: no-store`, creating tickets after the cached lookup; add `GET /terraform/providers/v1/files/{organizationId}/{providerId}/{versionId}/{filename}` exactly as in `contracts/registry-protocol.md`, including `ShallowEtagHeaderFilter.disableContentCaching(request)` and the presigned redirect (depends on T044, T045)
- [X] T047 [US1] Add the `permitAll` matcher for `GET /terraform/providers/v1/files/*/*/*/*` to `REG/configuration/authentication/dex/DexWebSecurityAdapter.java`, before `anyRequest().authenticated()`

### Implementation for User Story 1 (UI)

- [X] T048 [P] [US1] Add `hosted` to the provider types in `ui/src/domain/Providers/types.ts` and show a "Custom" label on hosted providers in `ui/src/domain/Providers/ProviderList.tsx` and `ui/src/domain/Providers/components/ProviderTable.tsx` (FR-002; User Story 1, scenario 1); cover it in `ui/src/domain/Providers/__tests__/ProviderList.test.tsx`

### Validation for User Story 1

- [ ] T049 [US1] Run [quickstart.md](quickstart.md) steps 1 to 3 in the devcontainer, with `terraform` and `tofu` on the host and in a Terrakube workspace; also confirm research O3 (relative URLs with the oldest supported CLI releases) and O4 (bearer `PUT` passes without a CSRF exemption), and write the outcomes into the "Open items" section of `specs/001-custom-provider-upload/research.md`
- [X] T050 [US1] Run the check for research O1 from [quickstart.md](quickstart.md) step 8 (a 500 MiB package on S3-compatible storage). If the write fails on the client timeouts, give `writeRegistryObject` in `API/plugin/storage/aws/AwsStorageTypeServiceImpl.java` its own timeout or a multipart upload; record the outcome in `specs/001-custom-provider-upload/research.md`

**Checkpoint**: User Story 1 works end to end with `curl`, Terraform, and OpenTofu. This is the MVP.

---

## Phase 4: User Story 2 - Publish from a release pipeline (Priority: P2)

**Goal**: A pipeline publishes a release with a token and no human step; repeating an interrupted run completes it; two competing runs cannot mix files.

**Independent Test**: [quickstart.md](quickstart.md) steps 4 and 5: run the publish loop twice over a five-platform release with a token; the second run reports every finished file as unchanged; the refusal table matches.

### Tests for User Story 2 ⚠️ write first, see them fail

- [X] T051 [P] [US2] Write `API-T/ProviderPublishIdempotencyTest.java`: repeating every upload of a published version returns `200` with `result: unchanged` and changes no row, object, or event; after three of five packages a second full run adds the two missing ones; a platform whose row was deleted, or whose object is missing from storage, is written again; a different checksums file or signature returns `409 version_exists`; a version with status `removed` returns `409 version_removed` After a version is deleted, the same version number with a different checksums file is accepted as a new version with a new storage prefix. A storage write that fails returns `503 storage_unavailable` with `Retry-After`, leaves no row and no event, and the same upload then succeeds
- [X] T052 [P] [US2] Write `API-T/ProviderPublishConcurrencyTest.java`: two threads upload different checksums files for the same new version at the same time; exactly one is kept, the other gets `409 version_exists`, and one version row exists; two threads upload the same package at the same time and one platform row exists
- [X] T053 [P] [US2] Write `API-T/ProviderPublishAccessTest.java`: a personal access token and a team token with "manage providers" can publish; a team token without it, a revoked token, and a manager token of another organization cannot; the response to a refused request reveals nothing about the provider

### Implementation for User Story 2

- [X] T054 [US2] In `API/plugin/provider/publish/ProviderPublishService.java` add the concurrency rules of research D10: insert a new version in its own short transaction and, on a unique-constraint failure, read the row the other request created; take a pessimistic write lock on the `version` row (new method in `API/repository/ProviderVersionRepository.java`) before setting the checksums file, verifying, or inserting a platform, and re-read under the lock
- [X] T055 [US2] In `API/plugin/provider/publish/ProviderPublishService.java` add the repeat rules of research D5: byte-identical checksums file or signature is `unchanged`; a published platform is `unchanged` only when its row matches the checksums entry and `registryObjectExists` is true, otherwise object and row are written again
- [X] T056 [US2] Complete the response of `API/plugin/provider/publish/ProviderPublishController.java` per `contracts/publish-api.md`: the success body with `result`, `versionState`, and `warnings` (expired signing key; visibility within 60 seconds), every error code in the table with a detail that names the file or value and states the limit where one applies (FR-027), and `503 storage_unavailable` with `Retry-After`
- [X] T057 [P] [US2] Write `docs/ops/registry-provider-publishing.md`: how to build and sign a release that can be published, the signing key and provider setup, the pipeline script from `contracts/publish-api.md`, how consumers reference and install the provider, lock files for several platforms, the settings of research D14, the requirement that `api` and `registry` use the same storage, the ingress body-size setting, and the 60 second visibility delay. Add it to the index in `docs/README.md`
- [ ] T058 [US2] Run [quickstart.md](quickstart.md) steps 4 and 5 and compare every row of the refusal table with the observed status and code Then run the SC-002 check of quickstart step 8 (ten platforms, under 10 minutes) and record the time in `specs/001-custom-provider-upload/research.md`

**Checkpoint**: User Stories 1 and 2 work; a pipeline can publish unattended and safely re-run.

---

## Phase 5: User Story 3 - Review and manage uploaded versions (Priority: P3)

**Goal**: In the UI a registry owner creates a custom provider, publishes versions with per-file progress, sees platforms, publisher, time, and status, manages signing keys, deprecates versions, and deletes versions and providers with their files.

**Independent Test**: [quickstart.md](quickstart.md) step 7, in the browser only: add a platform to one version, deprecate another with a message, delete a version, delete the provider; after each step consumers see the change and deleted files can no longer be downloaded.

### Tests for User Story 3 ⚠️ write first, see them fail

- [X] T059 [P] [US3] Write `API-T/ProviderHostedStorageCleanupTest.java`: deleting a hosted version records `version_deleted` and, after commit, removes every object under its prefix; deleting a hosted provider records `provider_deleted` and removes its prefix; deleting one platform records `platform_deleted` and removes no object; deleting a provider that is not hosted schedules no storage work; events remain after the provider is gone
- [X] T060 [P] [US3] Write `ui/src/domain/Providers/__tests__/releaseFiles.test.ts`: a set of chosen files is ordered checksums file, signature, manifest, packages; the version and provider name are read from the names; files for another provider or with mixed versions, a missing checksums file, and a missing signature are reported before any upload
- [X] T061 [P] [US3] Write `ui/src/domain/Providers/__tests__/PublishVersionDrawer.test.tsx`: files upload in order with a progress and a result per file; a refused file shows the server's detail and stops the files after it; the result of each finished file stays visible; the drawer cannot be opened without `manageProvider` When no manifest file is among the chosen files, the drawer asks for the protocol versions (default `5.0`) and sets them on the version after the upload
- [X] T062 [P] [US3] Extend `ui/src/domain/Providers/__tests__/ProviderDetails.test.tsx` for a hosted provider: the versions table shows platforms, size, publisher, publish time, status, and signing key; a draft version is marked as incomplete; delete of a version asks for confirmation and warns that workspaces using it will fail at `init`; the activity list shows events
- [X] T063 [P] [US3] Write `ui/src/domain/Settings/__tests__/ProviderSigningKeys.test.tsx`, modeled on `ui/src/domain/Settings/__tests__/Tags.test.tsx`: keys are listed with key id, identity, who added them, and when; add, describe, and delete call the JSON:API; the server's refusal for a key in use is shown; write actions are disabled without `manageProvider`

### Implementation for User Story 3 (API)

- [X] T064 [P] [US3] Create `API/plugin/scheduler/provider/DeleteProviderStorageJob.java`, modeled on `API/plugin/scheduler/module/DeleteStorageCacheJob.java`: it receives a key prefix and calls `deleteRegistryObjects`
- [X] T065 [US3] Create `API/rs/hooks/provider/ProviderVersionManageHook.java` and bind it in `Version.java`; extend `ProviderManageHook.java`; create `API/rs/hooks/provider/ProviderImplementationManageHook.java` and bind it in `Implementation.java`. On delete of a hosted version or provider: record the event and schedule `DeleteProviderStorageJob` for its prefix after commit (research D12). On delete of a hosted platform: record `platform_deleted` only

### Implementation for User Story 3 (UI)

- [X] T066 [P] [US3] Extend `ui/src/domain/Providers/types.ts` with the version fields `verified`, signing key, publisher and publish time, the platform fields size and audit, and types for signing keys and publish events, matching `ui/src/domain/generated/apiResources.ts`
- [X] T067 [P] [US3] Create `ui/src/domain/Providers/releaseFiles.ts` to make T060 pass: parse standard release names, validate a chosen set, and order it for upload
- [X] T068 [US3] Extend `ui/src/domain/Providers/providerService.ts` with the requests of `contracts/json-api-resources.md`: create a hosted provider; get a provider with versions, platforms, and signing key; upload one release file with `axiosInstance.put` to `apiUrl('/provider/v1/...')` and `onUploadProgress`; list, create, update, and delete signing keys; list publish events; delete a hosted version in one request (depends on T066) Also: update a version's `protocols`
- [X] T069 [P] [US3] Create `ui/src/domain/Providers/components/CreateProviderModal.tsx`: name (validated with the rule of research D15) and description; creates a provider with `hosted: true` and opens its page
- [X] T070 [US3] In `ui/src/domain/Modules/Registry.tsx` add the "Publish provider" action for users with `manageProvider`, which opens `CreateProviderModal`
- [X] T071 [US3] Create `ui/src/domain/Providers/components/PublishVersionDrawer.tsx` with antd `Upload.Dragger` to make T061 pass: choose release files, show the validation of `releaseFiles.ts`, upload in order with a progress bar and the result or the server's refusal per file; when opened from an existing version it adds platforms to that version When the chosen files hold no `..._manifest.json`, show a "Protocol versions" field (default `5.0`) and set the version's `protocols` after the upload (FR-003)
- [X] T072 [US3] Extend `ui/src/domain/Providers/ProviderDetails.tsx` for a hosted provider to make T062 pass: versions table, "Publish version" and "Add platform" actions, status change through the existing `VersionStatusModal`, delete of a platform and of a version through `DeleteConfirmationModal` with the warnings of the spec's edge cases (workspaces that use the version; lock files after a version number is published again), provider delete in one request, and the activity list A manager can also edit a version's protocol versions
- [X] T073 [P] [US3] Create `ui/src/domain/Settings/ProviderSigningKeys.tsx`, modeled on `ui/src/domain/Settings/SSHKeys.tsx`, to make T063 pass: list, add (paste the ASCII-armored public key), describe, and delete signing keys
- [X] T074 [US3] Register the settings tab: slug `provider-signing-keys` and label in `ui/src/domain/Settings/Settings.tsx` (pass `permissions.manageProvider`), an entry under "Security" in `ui/src/components/layout/AppSidebar/AppSidebar.tsx`, and the route `/organizations/:orgid/settings/provider-signing-keys` in `ui/src/domain/Home/App.tsx`
- [X] T075 [P] [US3] Add a "Publishing in the UI" section to `docs/ops/registry-provider-publishing.md`: creating a custom provider, registering a signing key in the settings, publishing a version and adding a platform in the drawer, deprecating and deleting (FR-030)
- [X] T076 [US3] Run [quickstart.md](quickstart.md) step 7 in the browser, then `yarn check` in `ui/`

**Checkpoint**: Publishing and management work in the UI without `curl`.

---

## Phase 6: User Story 4 - Read the provider's documentation in Terrakube (Priority: P3)

**Goal**: A publisher uploads the documentation of a version as one archive; members read it in the UI with grouped navigation, a version switch, working links between pages, and shareable addresses; uploaded content cannot run active content.

**Independent Test**: [quickstart.md](quickstart.md) step 6: upload a set with an overview, a resource in a subcategory, and a guide; as a viewer reach every page, follow a link between pages, switch version, and confirm the script in the test page did not run.

### Tests for User Story 4 ⚠️ write first, see them fail

- [X] T077 [P] [US4] Write `API-T/plugin/provider/publish/ProviderDocumentationArchiveTest.java`: the standard layout, an optional leading `docs/` directory, and the legacy `r/`, `d/`, `.html.md`, `.html.markdown` forms map to the kinds of `data-model.md` `ProviderDocumentationPage.kind`; frontmatter gives title, subcategory, and description and is removed from the content; a page without `page_title` takes its slug; directory entries are ignored; other files, an oversized page, a page that is not UTF-8, and unreadable frontmatter are skipped with a reason; over-limit total size, page count, or entry count, a highly compressed entry that expands past the limit, a file that is not a zip, and an archive with no page are refused with the codes of `contracts/publish-api.md`; frontmatter with a YAML tag or anchor bomb does not instantiate classes or exhaust memory Include a fixture set under `api/src/test/resources/provider-docs/` that reproduces the output of the standard documentation generator (frontmatter with `page_title`, `subcategory`, `description`; schema sections with nested blocks; inline HTML anchors) and assert that every page of it is in the navigation (SC-009)
- [X] T078 [P] [US4] Write `API-T/ProviderDocumentationControllerTest.java`: upload creates the set, `navigation`, and pages and records `documentation_published`; a second upload replaces every page in one transaction and updates who and when; a manager can delete the set and a viewer cannot; a viewer reads the navigation and one page by `kind` and `slug` through JSON:API; documentation of a version with status `removed` is not readable; a version without packages accepts documentation; a faulty set never changes the version's platforms; deleting the version deletes the set and its pages
- [X] T079 [P] [US4] Write `ui/src/domain/Providers/__tests__/docsNav.test.ts`: navigation entries group by kind and subcategory with "Beta" and "Deprecated" last; reader paths are built and parsed for version, kind, and slug; relative, bare, and absolute in-set link targets resolve to a page; a target outside the navigation resolves to "not found"; typing part of a name narrows the list
- [X] T080 [P] [US4] Write `ui/src/domain/Providers/__tests__/DocsMarkdown.test.tsx`: headings, lists, tables, and code blocks render; each code block has a copy button; `->`, `~>`, and `!>` paragraphs render as note, caution, and warning; an in-set link renders as an in-app link for the same version; an external link opens in a new tab with `rel="noopener noreferrer"`; a `javascript:` link is removed; `<script>`, inline event handlers, and `<iframe>` do not reach the DOM; an image with a relative source shows its alternative text only
- [X] T081 [P] [US4] Write `ui/src/domain/Providers/__tests__/ProviderDocs.test.tsx`: without a version in the address the latest published version opens; without a kind the overview opens, or the first page when there is none; switching version changes the address, the navigation, and the page; a version without documentation shows that message and offers the other versions; a slug that is not in the navigation shows "page not found" inside the reader; a deprecated version shows its message above the page

### Implementation for User Story 4 (API)

- [X] T082 [US4] Append changesets to `api/src/main/resources/db/changelog/local/changelog-2.35.0-provider-hosting.xml` for the tables `provider_documentation` and `provider_documentation_page` with their constraints, exactly as in `data-model.md`; do not change the changesets already released
- [X] T083 [P] [US4] Create `API/rs/provider/documentation/ProviderDocumentation.java` and `API/repository/ProviderDocumentationRepository.java` with `data-model.md` `ProviderDocumentation.id`, `ProviderDocumentation.version`, `ProviderDocumentation.navigation`, `ProviderDocumentation.pageCount`, `ProviderDocumentation.totalBytes`, `ProviderDocumentation.page`, and the audit fields
- [X] T084 [P] [US4] Create `API/rs/provider/documentation/ProviderDocumentationPage.java` and `API/repository/ProviderDocumentationPageRepository.java` with `data-model.md` `ProviderDocumentationPage.id`, `ProviderDocumentationPage.documentation`, `ProviderDocumentationPage.kind`, `ProviderDocumentationPage.slug`, `ProviderDocumentationPage.title`, `ProviderDocumentationPage.subcategory`, `ProviderDocumentationPage.description`, `ProviderDocumentationPage.content`
- [X] T085 [US4] Add `data-model.md` `Version.documentation` to `API/rs/provider/implementation/Version.java`; create the checks `TeamViewProviderDocumentation` (false when the version's status is `removed`) and `TeamManageProviderDocumentation` in `API/rs/checks/provider/` and apply the permissions of `data-model.md` to both documentation entities; bind `ProviderParentGuardHook` to their parent fields
- [X] T086 [US4] Implement `API/plugin/provider/publish/ProviderDocumentationService.java` to make T077 pass: read the spooled archive entry by entry with bounded streams and the limits of `ProviderPublishProperties`; parse frontmatter with SnakeYAML's `SafeConstructor` under a size and alias limit; build pages and the `navigation` JSON; replace the set in one transaction by bulk-deleting the old pages and set and flushing before the insert (research D8); record `documentation_published`
- [X] T087 [US4] Add `PUT /provider/v1/organization/{organization}/provider/{provider}/version/{version}/documentation` to `API/plugin/provider/publish/ProviderPublishController.java` per `contracts/publish-api.md`, with the same access check as the file endpoint and the `skipped` list in the response
- [X] T088 [US4] Create `API/rs/hooks/provider/ProviderDocumentationManageHook.java` and bind it in `ProviderDocumentation.java`: on delete record `documentation_deleted`
- [X] T089 [US4] Regenerate `ui/src/domain/generated/resource-model.json` and `ui/src/domain/generated/apiResources.ts` as in T025

### Implementation for User Story 4 (UI)

- [X] T090 [P] [US4] Create `ui/src/domain/Providers/docs/docsNav.ts` to make T079 pass
- [X] T091 [P] [US4] Create `ui/src/domain/Providers/docs/DocsMarkdown.tsx` and `ui/src/domain/Providers/docs/ProviderDocs.css` to make T080 pass, following the rendering rules of `contracts/json-api-resources.md` and the lazy-loaded pipeline of `ui/src/domain/Modules/Details.tsx`; style with the `--tk-*` theme variables so that light and dark themes both work
- [X] T092 [US4] Add to `ui/src/domain/Providers/providerService.ts` and `types.ts`: get the documentation of a version (navigation, page count, who and when), get one page by `kind` and `slug`, upload a documentation archive with progress, delete a documentation set
- [X] T093 [US4] Create `ui/src/domain/Providers/docs/ProviderDocs.tsx` to make T081 pass: navigation with a name filter, version switch, page area with `DocsMarkdown`, and the empty and "not found" states
- [X] T094 [US4] Add the route `/organizations/:orgid/registry/providers/:providerid/docs/:version?/:kind?/:slug?` to `ui/src/domain/Home/App.tsx`, before the catch-all registry route and with one shared page handle for the provider routes, so that switching version or page does not remount the screen
- [X] T095 [P] [US4] Create `ui/src/domain/Providers/components/UploadDocumentationModal.tsx`: choose one zip archive, upload with progress, show page count and the `skipped` list, and offer "Delete documentation" for a manager
- [X] T096 [US4] In `ui/src/domain/Providers/ProviderDetails.tsx` add, for a hosted provider, the "Documentation" link to the reader for the selected version and the "Upload documentation" action per version; keep the public registry link for imported providers
- [X] T097 [US4] Add the documentation upload to the pipeline script and a "Documentation" section (layout, limits, how to replace) to `docs/ops/registry-provider-publishing.md`
- [X] T098 [US4] Run [quickstart.md](quickstart.md) step 6 in the browser, then `yarn check` in `ui/`

**Checkpoint**: All four user stories work independently.

---

## Phase 7: Polish & Cross-Cutting Concerns

**Purpose**: Checks and documentation that span the stories

- [ ] T099 [P] Run the checks for research O2 (Ed25519 key) and O8 (expired key) from [quickstart.md](quickstart.md) step 8 with Terraform and OpenTofu. Accept each in `API/plugin/provider/publish/SigningKeyParser.java` and `SignatureVerifier.java` only if both CLIs install; update their tests and record the outcome in `specs/001-custom-provider-upload/research.md`
- [ ] T100 [P] Run the check for research O5 (500 MiB through the devcontainer proxy and the Helm chart's ingress) and write the required setting into `docs/ops/registry-provider-publishing.md`
- [ ] T101 [P] Run the SC-010 check of [quickstart.md](quickstart.md) step 8 (500 documentation pages; navigation and one page in under 2 seconds; no request returns more than one page's text). If it fails, fix the read path in `ui/src/domain/Providers/providerService.ts` or the navigation size in `API/plugin/provider/publish/ProviderDocumentationService.java`; record the outcome in `specs/001-custom-provider-upload/research.md`
- [X] T102 [P] In `docs/ops/registry-provider-mirror.md`, section "Providers in Terrakube's private provider registry", say that uploaded providers are not served by the mirror and link to `docs/ops/registry-provider-publishing.md`
- [X] T103 [P] Update `docs/contributing/code-map.md` (API and registry sections) with the publish package, the new entities, and the files endpoint
- [ ] T104 [P] Write `e2e/tests/hosted-provider.spec.ts`, modeled on `e2e/tests/public-provider.spec.ts`: create a custom provider, register a signing key, publish a small test release in the UI, and open its documentation
- [X] T105 Review the finished code against `.agents/rules/security-authorization.md` and the Constitution Check of `specs/001-custom-provider-upload/plan.md`: fail-closed paths, internal token refusal, no fallback secret, no lookup in the files endpoint, no storage or network call inside a transaction, spooled files deleted on every path
- [X] T106 Run the automated test commands of [quickstart.md](quickstart.md) ("Automated tests"), then the full `api` and `registry` test suites and `yarn check` in `ui/`; confirm `git status` shows no difference in `ui/src/domain/generated/`
- [ ] T107 Run [quickstart.md](quickstart.md) from step 1 to step 8 on a clean devcontainer and check each "Expected" result

---

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: no dependencies
- **Foundational (Phase 2)**: depends on Setup; blocks every user story
- **US1 (Phase 3)**: depends on Foundational
- **US2 (Phase 4)**: depends on US1 (it hardens the publish service and controller that US1 creates)
- **US3 (Phase 5)**: depends on Foundational for its API tasks; its UI needs the publish endpoint of US1
- **US4 (Phase 6)**: depends on Foundational and on the publish controller and access check of US1 (T040, T042); its UI tasks T092 and T096 touch files that US3 also edits, so do them after US3 or merge with care
- **Polish (Phase 7)**: depends on the stories that are in the delivery

### Order inside Phase 2

`T004 → T005 → (T006, T007, T008, T009, T010) → T011 → T012 → T013 → (T014, T015, T019) → T016 → (T017, T018, T020) → (T021, T022) → T025`. `T023 → T024` can run beside all of this at any time after Phase 1.

### Within Each User Story

- Tests are written first and must fail before the implementation
- Value classes and parsers before the service; the service before the controller
- API before registry in US1 is not required: T043 to T047 can proceed beside T035 to T042, against the contract
- UI service functions before the components that call them

### Parallel Opportunities

- Phase 1: T002 and T003
- Phase 2: T007 to T010 (each edits its own file); T014, T015, and T019; T017, T018, and T020; T022 beside T021; T023 and T024 beside the rest
- US1: all tests T026 to T029 and T031 to T034; T035 to T039; T043 and T044; T048; the API and registry tracks
- US2: T051 to T053; T057 beside the code
- US3: T059 to T063; T064, T066, T067, T069, T073, T075
- US4: T077 to T081; T083 and T084; T090, T091, T095
- Polish: T099 to T104

---

## Parallel Example: User Story 1

```bash
# Tests first, all in different files:
Task: "T026 ProviderPublishReleaseFileNameTest"
Task: "T027 ProviderPublishChecksumsFileTest"
Task: "T028 ProviderPublishSignatureVerifierTest"
Task: "T029 ProviderPublishPackageInspectorTest"
Task: "T031 ModuleDownloadTicketServiceTest (provider file tickets)"
Task: "T032 ProviderServiceImplHostedTest"
Task: "T033 ProviderFileEndpointTest"
Task: "T034 ProviderFileDexSecurityTest"

# Then the value classes, all in different files:
Task: "T035 ReleaseFileName"
Task: "T036 ChecksumsFile"
Task: "T037 SignatureVerifier"
Task: "T038 PackageInspector"
Task: "T039 ProviderPublishException and handler"

# API track and registry track side by side:
Task: "T040 → T041 → T042 (api)"
Task: "T043, T044 → T045 → T046 → T047 (registry)"
```

---

## Implementation Strategy

### MVP First (User Story 1 Only)

1. Phase 1: Setup
2. Phase 2: Foundational. Stop after T004 and after T012 and read the results: they decide T005's constraints and T013's placement of checks
3. Phase 3: User Story 1
4. **Stop and validate**: quickstart steps 1 to 3 with `curl`, Terraform, and OpenTofu, and the large-object check T050
5. The MVP is usable from a script: a signing key through JSON:API, a release through the publish endpoint, installs through the standard protocol. In the UI it shows the provider with a "Custom" label and nothing more

### Incremental Delivery

1. Setup and Foundational: signing keys and hosted providers exist, protected, with nothing to install yet
2. US1: publish and install (MVP)
3. US2: safe for pipelines; operations guide
4. US3: everything in the UI; deletes clean up storage
5. US4: documentation

Each step leaves the earlier ones working. The Liquibase file grows by appended changesets only (T005, then T082).

### Parallel Team Strategy

After Phase 2:

- Developer A: US1 API track (T035 to T042), then US2
- Developer B: US1 registry track (T043 to T047), then US3 API tasks (T064, T065)
- Developer C: US3 UI against the contract (T066 to T074), then US4 UI
- US4 API (T082 to T089) can start as soon as T040 and T042 exist

---

## Notes

- Run `api` tests with JDK 25 and `-am`, as described in `docs/contributing/code-map.md`
- After any entity or Liquibase change, the generated model must be regenerated and committed (T025, T089)
- The UI must pass ESLint, Prettier, and TypeScript with no unused imports or variables (`yarn check`)
- Commit after each task or small group of tasks; keep a test with the behavior it verifies
- Stop at each checkpoint and validate the story on its own
