# Research: Custom Provider Upload to the Private Registry

**Date**: 2026-12-10 | **Spec**: [spec.md](spec.md) | **Plan**: [plan.md](plan.md)

This file records the decisions the plan rests on. Each decision lists what was chosen, why, and what was rejected. Facts about the code base were read from this repository at commit `64b15d90b`. Facts about Terraform and OpenTofu were read from their source and documentation (Terraform `main` and v1.17.3, OpenTofu `main` and v1.13.11).

## Findings that constrain the design

| # | Finding | Source |
|---|---------|--------|
| F1 | Terraform and OpenTofu send the registry token only on the `versions` and `download/{os}/{arch}` requests. They fetch `shasums_url`, `shasums_signature_url`, and `download_url` with no credentials, on any host. | `internal/getproviders/registry_client.go`, `internal/providercache/package_install.go` in both CLIs |
| F2 | Both CLIs resolve all three URLs relative to the metadata response and follow redirects (Go default, up to 10). | same files; redirects are inferred from the absence of `CheckRedirect` |
| F3 | Both CLIs fail the install when a private registry returns no signing key or a signature that does not verify. OpenTofu skips the check only for `registry.opentofu.org`. | `package_authentication.go` in both CLIs |
| F4 | The signature must be a binary detached signature. An ASCII-armored signature is not accepted. | provider publishing documentation; both CLIs call `openpgp.CheckDetachedSignature` |
| F5 | `SHA256SUMS` is the output of `sha256sum`: one `<64 hex>  <filename>` line per file. Release files are named `terraform-provider-{NAME}_{VERSION}_{OS}_{ARCH}.zip`, `..._SHA256SUMS`, `..._SHA256SUMS.sig`, and `..._manifest.json` (protocol versions; read by registries, not by the CLI). | provider publishing documentation |
| F6 | `providers lock` works against a private registry. It takes `zh:` hashes for all platforms from the signed `SHA256SUMS`. | `providers_lock.go` in both CLIs |
| F7 | The registry service has no upload endpoint, no delete or list operation on its storage, and no PGP library. Its only authorization is organization membership; it has no notion of "may manage providers". | `registry/.../plugin/storage/StorageService.java`, `ModuleAuthorizationService.java`, `registry/pom.xml` |
| F8 | The registry already serves files without a token through short-lived HMAC tickets (`ModuleDownloadTicketService`, 300 s, keyed with the internal secret), then redirects to a presigned storage URL or streams the object. | `ProviderMirrorWebServiceImpl.java:75-106` |
| F9 | The API accepts large raw `PUT` bodies today (configuration versions, up to 1 GiB) through `UploadSpool` and `SizeLimitedInputStream`. It has user authentication, `RbacService.canManageProvider`, and storage deletion. | `RemoteTfeService.java:1903-1955`, `StorageTypeService.java` |
| F10 | The API and the registry use the same bucket or storage account by default (same environment variables). The API already deletes registry objects when a module is deleted. | `registry/.../application.properties:29-76`, `ModuleManageHook.java:104-138` |
| F11 | The unique constraints `const_provider`, `const_version`, and `const_implementation` are declared with `deferrable="true"` and `disabled="true"`. Liquibase applies `disabled` only on Oracle, so on the supported databases they are most likely enforced, at commit time on PostgreSQL. This was not checked against a running database. | `changelog-1.2.xml`; Liquibase `AddUniqueConstraintGenerator`; see O7 |
| F12 | `Provider`, `Version`, and `Implementation` have no audit columns. Every URL and key column on `implementation` is `NOT NULL`. | `changelog-1.2.xml`, entity classes |
| F13 | The registry's ETag filter buffers every response under `/terraform/providers/v1/*`. | `HttpCacheConfig.java:21` |
| F14 | The UI has no file upload anywhere. It renders Markdown with `react-markdown`, `remark-gfm`, `rehype-raw`, and `rehype-sanitize`. It has no syntax highlighter and no YAML library. | `ui/src/domain/Modules/Details.tsx:36-55`, `ui/package.json` |
| F15 | HCP Terraform's private registry does not support provider documentation. Its publish API is four JSON:API calls plus uploads to pre-signed URLs. No first-party tool publishes to it. | HCP Terraform private registry documentation |
| F16 | The standard documentation layout is `index.md` plus `resources/`, `data-sources/`, `functions/`, `guides/`, `ephemeral-resources/`, `actions/`, `list-resources/`. Frontmatter keys are `page_title`, `subcategory`, `description`. The public registry limits a page to 500 KB and a set to 2000 files. Callouts are paragraphs that start with `->`, `~>`, or `!>`. | provider documentation guide, `terraform-plugin-docs` |
| F17 | The registry reads provider data through `TerrakubeClient.searchOrganizationProviders`, whose response classes live in the external `terrakube-client` library and have no fields for anything new. Unknown fields are dropped silently. The registry also defines Feign clients of its own (`TokenStatusClient`, `RegistryVcsClient`). | `ProviderServiceImpl.java:150`, `TerrakubeClientConfiguration.java` |
| F18 | `Provider` lets a manager update `name`, `imported`, and `registryNamespace`. Setting `imported` starts `ProviderRefreshJob`, which writes `version` and `implementation` rows through repositories. | `Provider.java`, `ProviderManageHook.java`, `ProviderRefreshJob.java` |
| F19 | Parent entities that own their children declare `cascade = CascadeType.REMOVE` on the collection (`Module.version`, `Webhook`, `NotificationConfiguration`). `Provider.version` and `Version.implementation` do not; the UI deletes children one by one. | `Module.java:84`, `providerService.ts:146-186` |

## Decisions

### D1. Uploads go to the API, not to the registry service

- **Decision**: A new controller in `api` receives release files and documentation. The registry service only serves them.
- **Rationale**: Publishing needs the "manage providers" permission, row creation, signature and checksum checks, and storage deletion. The API has all of these (F9). The registry has none of them (F7), and adding a permission check there would mean changing the external `terrakube-spring-boot-starter` library.
- **Alternatives considered**:
  - *Upload to the registry service*: rejected for the reasons above.
  - *Direct upload to storage through pre-signed URLs, as HCP does*: rejected. The file would be visible in storage before its checksum is checked, a finalize step would be needed, and local storage has no pre-signed URLs (FR-029).

### D2. One publish endpoint, addressed by names, one file per request

- **Decision**: `PUT /provider/v1/organization/{organization}/provider/{provider}/version/{version}/file/{filename}` with the file as the raw request body. The file's role is decided by its standard release name (F5). The checksums file of an unknown version creates the version (D5).
- **Rationale**: A pipeline publishes with one loop over the release directory and no renaming (FR-006, FR-022). Repeating the loop is safe because an identical file is a no-op (see D5). Raw bodies follow the existing upload pattern; the API uses no multipart anywhere.
- **Alternatives considered**:
  - *HCP-compatible endpoints under `/remote/tfe/v2`*: rejected. No widely used tool depends on them (F15), and they would be a second, hand-written CRUD surface next to Elide.
  - *Create versions through Elide, then upload by id*: rejected. The pipeline would need to create, look up ids, and handle "already exists" itself. Two creation paths would also need the same validation twice.
  - *Multipart upload of the whole release*: rejected. A failed request would lose every file, and the limit would apply to the whole release.

### D3. Rows of a hosted provider are written only by the publish service

- **Decision**: A provider gets a flag `hosted`. For a hosted provider, `version` and `implementation` rows are created by the publish service only. Reads, status changes, and deletes stay in Elide. `provider` and `provider_signing_key` are created through Elide.
- **Enforcement**: by Elide permission checks, which apply to JSON:API and GraphQL alike and to every caller, including the registry-service token.
  - A new check, true when the row's provider is not hosted, is added to the create permission of `version` and `implementation` and to the update permission of their attribute fields. For `version`, the fields `status`, `deprecationMessage`, and `protocols` stay updatable.
  - On `provider`, `hosted` is never updatable, and `name`, `imported`, and `registryNamespace` are not updatable when the provider is hosted (F18). A rename would break every stored file name, and `imported` would start the public-registry refresh.
  - `ProviderRefreshJob` and `ProviderRefreshService` skip hosted providers explicitly, so the rule does not depend on `imported` alone.
  - Relationship fields stay updatable by managers, because Elide updates the other side of a relationship when a row is deleted. A field hook refuses moving a row to another parent. See O6.
- **Rationale**: An `implementation` row then exists only when its package has been stored and verified. That gives FR-011 without an "in progress" state in the database, and it stops a manager, or a registry-service token, from writing a row that points at unchecked content. The publish service does not trust the row alone: before it answers "already published" it also compares the row with the checksums entry and checks that the object exists (D5).
- **Alternatives considered**: *An upload-state column on `implementation`*: rejected, because every reader would have to filter on it.

### D4. The registry serves files through tickets

- **Decision**: For a hosted provider the registry builds `download_url`, `shasums_url`, and `shasums_signature_url` as relative URLs to a new endpoint `GET /terraform/providers/v1/files/{organizationId}/{providerId}/{versionId}/{filename}?ticket=...`. The endpoint requires a valid ticket and nothing else. The path is the storage key (D7), so the endpoint makes no lookup: it checks the ticket, then redirects to a presigned storage URL when that is enabled, and streams the object otherwise.
- **Rationale**: The CLIs send no credentials on these URLs (F1), so the URL must authorize itself. The mechanism, its TTL setting, and its secret already exist (F8). Relative URLs work unchanged in single-domain deployments (F2). FR-019 is met because a ticket is bound to one file and expires in 300 s. An endpoint without lookups meets the project rule that unauthenticated endpoints are stateless, as the mirror archive endpoint does.
- **Consequence**: Tickets are issued only by the authenticated `download` endpoint, and only for listed versions. A ticket issued just before a version is removed or deleted stays usable until it expires (at most 300 s) or until the stored files are deleted.
- **Details**:
  - The endpoint must call `ShallowEtagHeaderFilter.disableContentCaching(request)`, as `module.zip` does, or the ETag filter buffers the whole package in memory (F13).
  - Tickets are added in the controller, after the cached lookup, and the response is sent with `Cache-Control: no-store`.
  - The ticket service must fail closed when the internal secret is blank. No fallback secret is allowed.
- **Alternatives considered**: *Pre-signed storage URLs directly in the metadata*: rejected as the only mechanism, because local storage has none. It stays available through the existing redirect.

### D5. Integrity: the checksums file is the unit of immutability

- **Decision**:
  1. `SHA256SUMS` is uploaded first. The first checksums file a version receives is the one it keeps: an identical upload returns `200`, a different one returns `409 version_exists`. The write is atomic (D10), so of two pipelines exactly one sets it.
  2. The signature is uploaded second and is verified on arrival against the stored checksums file and the organization's signing keys. A signature that does not verify is refused and nothing is stored, so a correct one can follow. A signature that arrives before the checksums file is refused (`409 checksums_required`).
  3. A package is accepted only after step 2, only if its name has an entry in `SHA256SUMS`, and only if its SHA-256 equals that entry. The API also checks that it is a zip archive that contains a file whose name starts with `terraform-provider-{name}`.
  4. A package that is already published returns `200` and changes nothing, provided the row matches the checksums entry and the stored object exists. Otherwise the object and the row are written again.
- **Rationale**: Every package is pinned by the signed checksums file, so immutability (FR-010) and idempotent re-runs (FR-022) follow from one rule. A deleted platform can only come back with identical content. The fixed order gives the second of two competing pipelines a clear answer, "the version already exists" (User Story 2, scenario 4), instead of a signature or checksum error. A checksums file uploaded by mistake is corrected by deleting the draft version.
- **Alternatives considered**: *Checksum supplied by the client in a header*: rejected; the signed file is the only trusted source.

### D6. Signing keys are an organization resource; the API verifies signatures with BouncyCastle

- **Decision**: A new Elide entity `provider_signing_key` holds a public key per organization. The API derives the key id and fingerprint from the uploaded armor. Verification uses `org.bouncycastle:bcpg-jdk18on` at the version of `bcpkix` already in `api/pom.xml` (1.87).
- **Rules**:
  - A private key block is refused with a message that says so (FR-013).
  - A signature made by the primary key or by a signing subkey of a registered key is accepted.
  - An expired key is accepted, with a warning in the response, on the assumption that both CLIs still install with it by default. That assumption is checked in O8; if a CLI refuses, the API refuses too.
  - An ASCII-armored signature is refused with a message that names the fix (F4).
  - RSA and DSA keys are accepted. Other algorithms are refused in the first version; see Open item O2.
  - A key cannot be deleted while a version refers to it (FR-014). The foreign key enforces this, and a hook turns the failure into a message that names the versions.
- **Rationale**: The spec assigns signing to the publisher (FR-009). Verifying at upload moves the failure from a consumer's `init` to the publisher's upload.
- **Alternatives considered**: *Keep the key inline on each `implementation`, as imported providers do*: rejected; it cannot support FR-012 to FR-014. *Shell out to `gpg`*: rejected; it is not in the image and adds a process boundary for untrusted input.

### D7. Storage layout and shared storage

- **Decision**: Files are stored under `providers/{organizationId}/{providerId}/{versionId}/{filename}`, in the place the registry's `readObject(key)` reads from (bucket root for AWS and GCP, container `registry` for Azure, `~/.terraform-spring-boot/local/` for local storage). `StorageTypeService` in the API gets three methods: write one registry object from a file, test whether a registry object exists, and delete all registry objects under a prefix.
- **Rationale**: Ids do not change when an organization is renamed, cannot carry path characters, and give a re-published version a new prefix, so stale objects of a deleted version can never be served. The key is also the path of the file endpoint (D4). The registry needs no new storage method.
- **Consequence**: The API and the registry must point at the same storage. This is the default (F10) and already required for module deletion. The operations guide states it.
- **Alternatives considered**: *Name-based keys like modules*: rejected for the reasons above.

### D8. Documentation is stored in the database and read through Elide

- **Decision**: The documentation of a version is uploaded as one zip archive of the documentation directory (`PUT .../version/{version}/documentation`). The API parses it and stores one `provider_documentation` row per version (with the navigation as JSON) and one `provider_documentation_page` row per page (with the Markdown text, frontmatter removed). The UI reads both through JSON:API.
- **Rationale**:
  - Replacing a set (FR-039) is one transaction: delete the old set with a bulk delete and flush, then insert the new one. The flush is required because Hibernate otherwise runs inserts before deletes and the unique keys would collide. Storage has no atomic replace for hundreds of objects.
  - Reading needs no new endpoint and reuses the existing permission checks (FR-038), as the project rules require for entity reads.
  - The navigation lives on the parent row, so opening the documentation loads one small row and one page, never all page texts (SC-010).
  - Frontmatter is parsed on the server with SnakeYAML's safe constructor, so the UI needs no YAML library (F14).
- **Removed versions**: the read check for documentation is false when the version's status is `removed`, so FR-040 holds in the API and not only in the UI.
- **Limits** (operator settings): 20 MiB uncompressed per set, 1 MiB per page, 2000 pages, 2000 archive entries. Archive entries are read with bounded streams, so a zip bomb is cut off at the limit.
- **Accepted layout**: F16, with an optional leading `docs/` directory, and the legacy `r/`, `d/` directories and `.html.md`, `.html.markdown` extensions mapped to the current kinds. Other files are skipped and named in the response. A page that fails a check is skipped with a reason; the upload still succeeds (FR-032).
- **Alternatives considered**:
  - *Pages as storage objects served by a custom endpoint*: rejected; no atomic replace and a hand-written read path.
  - *One request per page*: rejected; 500 requests per release and no atomic replace.
  - *Parse and render in the registry service, like module READMEs*: rejected; the registry cannot check "may view providers" and has no database.

### D9. Documentation is rendered in the browser with the existing sanitized pipeline

- **Decision**: A new `ProviderDocs` view renders pages with `react-markdown`, `remark-gfm`, `rehype-raw`, and `rehype-sanitize` (the module README pipeline), plus three component overrides: links, code blocks, and paragraphs.
  - Links to other pages of the set become in-app links for the same version. External links open in a new tab with `rel="noopener noreferrer"`. Only `http`, `https`, `mailto`, `#`, and in-app paths are allowed, as in `AnnouncementMarkdown`.
  - Code blocks get a copy button (`copyValue`).
  - Paragraphs that start with `->`, `~>`, or `!>` become note and warning blocks.
  - Images with a relative source show their alternative text only.
- **Rationale**: No new dependency. `rehype-sanitize` after `rehype-raw` removes scripts and event handlers (FR-037). The spec asks for copy, not highlighting, so no highlighter is added.
- **Alternatives considered**: *Render to HTML on the server*: rejected; it would add a Markdown library and a second sanitizer to the API.

### D10. Concurrency

- **Decision**:
  - *Creating a version*: the publish service inserts the row in its own short transaction. If the unique constraint rejects it, the service reads the row the other request created and continues.
  - *Setting the checksums file, verifying, adding a platform*: the publish service takes a pessimistic write lock on the `version` row, re-reads it, and then decides. The publish service is a Spring service, not an Elide hook, so the lock is an ordinary repository call.
  - *Provider name*: the create hook checks the name without regard to case and gives a readable message; the unique constraint is the final guard.
  - *Constraints*: the first foundation task proves with a test that `const_provider`, `const_version`, and `const_implementation` reject duplicates on PostgreSQL (O7). If one is missing, the migration adds it under a new name, behind preconditions for "constraint already exists" and "duplicates exist".
- **Rationale**: Two pipelines publishing the same version must not mix files (User Story 2, scenario 4). The row lock makes "first checksums file wins" (D5) atomic whatever the state of the constraints (F11).
- **Alternatives considered**: *Unique constraints only*: rejected; they do not order two writes to the same `version` row. *Locks inside Elide hooks*: rejected; not needed once versions are created by the publish service only.

### D11. Who and when: audit columns plus an event table

- **Decision**: `Provider`, `Version`, and `Implementation` extend the existing `GenericAuditFields`. A new read-only Elide entity `provider_publish_event` records each publish, platform upload, documentation replace or delete, version delete, provider delete, and signing key add or delete, with actor and time.
- **Rationale**: Audit columns show the publisher and time in the UI (FR-023). They disappear with the row, so deletes and replacements need a separate record (FR-028, FR-039).
- **Alternatives considered**: *Application log only*: rejected; FR-023 needs the data in the UI, and logs are not kept with the data.

### D12. Deleting

- **Decision**:
  - Child rows are removed by JPA: `cascade = CascadeType.REMOVE` on `Provider.version`, `Version.implementation`, `Version.documentation`, and `ProviderDocumentation.page`, as `Module.version` does (F19). This applies to all providers; it only makes deletes succeed that fail today.
  - Stored files are deleted by prefix only, for a whole version or a whole provider, by a Quartz job scheduled after commit, following `DeleteStorageCacheJob`.
  - Deleting one hosted `implementation` removes the row only. Its object stays until the version is deleted. It is verified content, no ticket is issued for it any more, and a later upload of the same platform finds it or rewrites it. Nothing ever deletes a single object, so a delete cannot race a re-upload.
- **Rationale**: FR-025. The storage call stays outside the database transaction. The existing UI helper `deleteProviderCascade` keeps working.
- **To prove first**: O6.

### D13. What consumers see

- **Decision**: The registry lists a version of a hosted provider only when its checksums are verified and it has at least one `implementation`. The existing 60 s provider caches stay; a new version becomes visible to consumers within that time.
- **How the registry reads the new fields**: through a Feign client defined in the registry (`RegistryProviderClient`) with its own response classes for `hosted`, `verified`, the ids, and the signing key. The shared `TerrakubeClient` models cannot carry them (F17), and a registry-local client avoids a release of the external library. `ProviderServiceImpl` moves its three provider queries to this client.
- **Rationale**: FR-011. A cache eviction call from the API to every registry replica is not worth its cost for a 60 s delay; the publish response says so.

### D14. Limits and settings

| Setting (API) | Environment variable | Default |
|---|---|---|
| `io.terrakube.provider.publish.max-package-size-bytes` | `ProviderMaxPackageSizeBytes` | 524288000 (500 MiB) |
| `io.terrakube.provider.publish.max-checksums-size-bytes` | `ProviderMaxChecksumsSizeBytes` | 1048576 |
| `io.terrakube.provider.publish.max-documentation-size-bytes` | `ProviderMaxDocumentationSizeBytes` | 20971520 (20 MiB, uncompressed) |
| `io.terrakube.provider.publish.max-documentation-page-size-bytes` | `ProviderMaxDocumentationPageSizeBytes` | 1048576 |
| `io.terrakube.provider.publish.max-documentation-pages` | `ProviderMaxDocumentationPages` | 2000 |

The registry reuses `io.terrakube.registry.ticket-ttl-seconds`.

### D15. Validation rules

- **Provider name**: lowercase letters, digits, and `-`; no leading or trailing `-`; at most 32 characters (the column length). This is the form a provider type must have in a source address.
- **Version**: semantic version `MAJOR.MINOR.PATCH` with optional pre-release and build parts, no leading `v`, at most 64 characters.
- **Platform**: `os` is one of `aix`, `darwin`, `dragonfly`, `freebsd`, `illumos`, `linux`, `netbsd`, `openbsd`, `solaris`, `windows`. `arch` is one of `386`, `amd64`, `arm`, `arm64`, `loong64`, `mips`, `mips64`, `mips64le`, `mipsle`, `ppc64`, `ppc64le`, `riscv64`, `s390x`. These are the Go operating system and architecture names a provider binary can be built for; the lists are deliberately wider than the platforms the CLIs are released for, and they live in one place (`ReleaseFileName`). They were chosen for this plan and were not checked against the CLIs' release lists.
- **File name**: must equal the name built from the provider name, the version, and the role (F5). The client's file name is never used to build a path except after this check.
- **Protocols**: taken from `..._manifest.json` when it is uploaded and matches its `SHA256SUMS` entry; `5.0` otherwise. A manager can change it later through Elide.

## Open items to verify during implementation

These do not block the design. Each has a check in [quickstart.md](quickstart.md).

- **O1. Large objects on S3**: the API's S3 client defaults to a 10 s call timeout and writes objects with a single `putObject`. Configuration uploads up to 1 GiB use the same path, so it may already be handled by deployment settings. Verify a 500 MiB package against S3-compatible storage; if it fails, give the registry-object write its own timeout or multipart upload.
- **O2. Key algorithms**: HCP documents RSA and DSA only. Test an Ed25519 key with both CLIs; accept it if both install, otherwise keep refusing it.
- **O3. Relative URLs**: the documentation promises relative resolution only for `download_url`; the code does it for all three. Confirm with the oldest supported Terraform and OpenTofu releases; fall back to absolute URLs if one fails.
- **O4. CSRF**: confirm that a `PUT` with a bearer token passes the API security chain without a CSRF exemption, as other bearer requests do.
- **O5. Ingress body size**: the 500 MiB default must pass the ingress in the Helm chart and the devcontainer proxy. Document the setting.
- **O6. Deletes through Elide**: when Elide deletes a row it also updates the other side of each relationship, which runs update permissions on those fields. Before any hosted-row restriction is written, an integration test must delete, through JSON:API and through GraphQL: a hosted version with platforms and documentation, a hosted provider, one platform, and one documentation set. The placement of the checks in D3 (attributes and create, not relationships) is adjusted to what the test shows.
- **O7. Existing unique constraints**: prove with a test on PostgreSQL that duplicate provider names, version numbers, and platforms are rejected (F11, D10).
- **O8. Expired keys**: sign with a key that has expired and install with both CLIs. Accept expired keys only if both install.

### Results (2026-12-10, local stand: API and registry jars, PostgreSQL 16, Redis 7, local storage and MinIO)

- **O1**: resolved. A 495 MiB package (518 581 802 bytes) was published to MinIO through the API and installed by Terraform 1.17.2. The S3 write now gets its own deadline scaled to the file size (60 s plus 1 s per MiB, `AwsStorageTypeServiceImpl.registryWriteTimeout`), because the client's defaults (10 s per call, 3 s per attempt) cannot carry a large PUT to a remote bucket. The local MinIO upload took 1 s, so this run does not prove the old limits would have failed; the change is based on the client configuration. A 514 MiB package was refused with `413 file_too_large` before it was read.
- **O3**: resolved. Terraform 1.10.5 and 1.17.2 and OpenTofu 1.11.14 and 1.13.9 install a published provider through the relative, ticketed URLs and verify its signature (Terraform reports "self-signed", OpenTofu "signed").
- **O4**: resolved. A `PUT` with a bearer token passes the API security chain without a CSRF exemption; without a bearer token the chain refuses it with `403`.
- **O7**: resolved. `const_provider`, `const_version` and `const_implementation` are enforced on PostgreSQL 16 (`ProviderHostedConstraintTest`).
- **O6**: resolved. Deletes of hosted versions, providers, platforms and documentation sets succeed through JSON:API and GraphQL (`ProviderHostedDeleteTest`, `ProviderDocumentationControllerTest`).
- **O2, O5, O8**: not run. O2 and O8 need keys the CLIs may refuse; Ed25519 keys stay refused and expired keys accepted with a warning until they are checked. O5 needs the devcontainer proxy and the Helm ingress.
- Not run either: installing in a Terrakube workspace (needs a running executor). The registry accepts the run token for its organization through the existing token classifier, unchanged by this feature.

## Out of scope, noted for later

- `ConfigurationUploadTicketService` falls back to a hardcoded secret when the internal secret is blank. This plan does not reuse that class and does not change it; it should be fixed separately.
- Serving hosted providers through the network mirror, and the `use_registry_credentials` field that OpenTofu 1.14 will add.
