# Data Model: Custom Provider Upload to the Private Registry

**Date**: 2026-12-10 | **Spec**: [spec.md](spec.md) | **Research**: [research.md](research.md)

**Terms**: the spec's "custom provider" and "uploaded provider" are a provider with `hosted = true`; the UI labels it "Custom". The spec's "platform package" is an `implementation` row plus its stored file.

All entities are Elide resources under `io.terrakube.api.rs.provider`. Every schema change below goes into one Liquibase file, `api/src/main/resources/db/changelog/local/changelog-2.35.0-provider-hosting.xml`, registered in `changelog.xml`. Ids are `UUID` stored as `varchar(36)`. Text payloads use a plain `@Column` on a `clob` column, never `@Lob`.

```text
organization 1 ── * provider 1 ── * version 1 ── * implementation
      │                 │              │ 1
      │                 │              └── 0..1 provider_documentation 1 ── * provider_documentation_page
      │                 │              * ── 0..1 provider_signing_key
      ├── * provider_signing_key
      └── * provider_publish_event
```

## Changed entities

### `provider` (`Provider`)

| Field | Column | Type | Change | Rules |
|---|---|---|---|---|
| `hosted` | `hosted` | boolean, not null, default `false` | new | Set at creation only (`@UpdatePermission(expression = "NONE")`). Cannot be `true` together with `imported`. |
| `name`, `imported`, `registryNamespace` | existing | existing | permission | Not updatable when `hosted` is `true`. Unchanged otherwise. |
| `version` | (inverse side) | one-to-many | `cascade = REMOVE` added | |
| audit fields | `created_date`, `created_by`, `updated_date`, `updated_by` | `GenericAuditFields` | new | Null on existing rows. |

- **Create hook** (all providers): the name is unique in the organization, compared without case. For `hosted = true` the name also follows rule D15.
- **Delete hook** (hosted): record an event and, after commit, schedule deletion of `providers/{organizationId}/{providerId}/`. Child rows go by cascade.
- **Refresh**: a hosted provider is never refreshed. `ProviderManageHook`, `ProviderRefreshService`, and `ProviderRefreshJob` skip `hosted` providers explicitly; a test pins this.
- Constraint: existing `const_provider (organization_id, name)`; see research O7.

### `version` (`Version`)

| Field | Column | Type | Change | Rules |
|---|---|---|---|---|
| `verified` | `verified` | boolean, not null, default `false` | new | Server-set. `true` once the checksums file and its signature have been verified. Not writable through Elide. |
| `signingKey` | `signing_key_id` | FK to `provider_signing_key`, nullable | new | Server-set at verification. Readable. The foreign key blocks deletion of a key in use. |
| `shasums` | `shasums` | clob, nullable | new | Server-set. `@Exclude`. The uploaded checksums file. |
| `shasumsSignature` | `shasums_signature` | clob, nullable | new | Server-set. `@Exclude`. The verified binary signature, Base64. |
| `documentation` | `documentation_id` | FK to `provider_documentation`, nullable, unique, lazy | new | `cascade = REMOVE`. Version owns the link so that loading a version never loads its documentation (the inverse side of a one-to-one cannot be lazy in Hibernate). Changed during implementation; see the note under `provider_documentation`. |
| `implementation` | (inverse side) | one-to-many | `cascade = REMOVE` added | |
| audit fields | as above | `GenericAuditFields` | new | `created_by` and `created_date` are the publisher and publish time shown in the UI. |

- **Hosted provider rules** (permission check "provider is not hosted"): create through Elide is refused. Of the attributes, only `status`, `deprecationMessage`, and `protocols` can be updated. The `provider` relationship cannot be changed to another provider (field hook).
- **Delete hook** (hosted): record an event and, after commit, schedule deletion of `providers/{organizationId}/{providerId}/{versionId}/`. Child rows go by cascade.
- Constraint: existing `const_version (provider_id, version_number)`; see research O7.

**States of a hosted version** (derived, not stored):

| State | Condition | Visible to consumers |
|---|---|---|
| Draft | `verified = false`; the checksums file is stored, its signature is not yet verified | no |
| Verified, no platform | `verified = true`, no `implementation` | no |
| Published | `verified = true`, at least one `implementation`, `status = active` | yes |
| Deprecated | as Published, `status = deprecated` | yes, with a warning |
| Removed | `status = removed` | no; uploads are refused |

```text
(checksums file) → Draft ──(signature verifies)──→ Verified ──(first package)──→ Published
                 │                                                                    │      ▲
                 └──────────────(delete)──────────────→ gone ←──(delete)──────────────┤      │
                                                                     deprecate / reactivate ─┘
```

### `implementation` (`Implementation`)

| Field | Column | Type | Change | Rules |
|---|---|---|---|---|
| `sizeBytes` | `size_bytes` | bigint, nullable | new | Server-set for hosted rows. |
| `downloadUrl`, `shasumsUrl`, `shasumsSignatureUrl`, `keyId`, `trustSignature`, `source`, `sourceUrl` | existing | existing | `NOT NULL` dropped | Null for hosted rows. Unchanged for imported providers. |
| audit fields | as above | `GenericAuditFields` | new | |

- **Hosted provider rules** (permission check "provider is not hosted"): create, and update of every attribute, through Elide are refused for every caller, including the registry service and super service tokens. The `version` relationship cannot be changed to another version (field hook). Delete is allowed for managers only and removes the row; the stored object stays until the version is deleted (research D12).
- The database holds published platforms only. The states "in progress" and "refused" that the spec lists for a platform package exist in the client during an upload and are never stored.
- For a hosted row: `filename` is the standard release name, `shasum` is the entry from the checksums file, `os` and `arch` come from the file name.
- Constraint: existing `const_implementation (version_id, os, arch)`; see research O7.

### `organization` (`Organization`)

New relationships `providerSigningKey` and `providerPublishEvent`, declared like `provider` and `ssh`.

## New entities

### `provider_signing_key` (`ProviderSigningKey`)

The public half of a key that publishers sign releases with (spec: Signing Key).

| Field | Column | Type | Rules |
|---|---|---|---|
| `id` | `id` | UUID | |
| `asciiArmor` | `ascii_armor` | clob, not null | Supplied by the user at creation. Immutable. At most 256 KiB. Must parse as exactly one public key ring. A private key block is refused. |
| `keyId` | `key_id` | varchar(16), not null | Server-derived: the primary key id, 16 uppercase hex characters. |
| `fingerprint` | `fingerprint` | varchar(64), not null | Server-derived. |
| `algorithm` | `algorithm` | varchar(32), not null | Server-derived. RSA or DSA (research D6, O2). |
| `identity` | `identity` | varchar(512) | Server-derived: the primary user id of the key. |
| `expiresDate` | `expires_date` | datetime, nullable | Server-derived. Informational. |
| `description` | `description` | varchar(256) | Optional. The only field a manager can update. |
| `organization` | `organization_id` | FK, not null | Immutable. |
| audit fields | | `GenericAuditFields` | Who registered the key and when. |

- Constraint: unique `(organization_id, key_id)`.
- Permissions: read `team view provider signing key OR user is a registry service`; create, update, delete `team manage provider signing key` (both checks use the same team rules as providers).
- Delete hook: refused while any `version.signing_key_id` refers to the key; the message names the versions (FR-014). Records an event.

### `provider_documentation` (`ProviderDocumentation`)

The documentation set of one version (spec: Documentation Set).

| Field | Column | Type | Rules |
|---|---|---|---|
| `id` | `id` | UUID | |
| `version` | (inverse side of `version.documentation_id`) | one-to-one | One set per version. |
| `navigation` | `navigation` | clob, not null | JSON written by the server: `[{ "kind", "slug", "title", "subcategory" }]`, sorted by kind, subcategory, title. |
| `pageCount` | `page_count` | int, not null | |
| `totalBytes` | `total_bytes` | bigint, not null | Sum of page text sizes. |
| `page` | (inverse side) | one-to-many | Removed with the set (`cascade = REMOVE`). |
| audit fields | | `GenericAuditFields` | Who uploaded or replaced the set and when. |

- Implementation note (2026-12-10): the link is stored on `version.documentation_id` instead of `provider_documentation.version_id`, so that the registry's version queries do not fetch every version's navigation.
- Permissions: read `team view provider documentation`, which is false when the version's status is `removed`; create `NONE` and attribute update `NONE` (the publish service writes it); delete `team manage provider documentation`. The `version` relationship is updatable by managers only so that deletes work, and cannot be changed to another version (research O6).
- Delete hook: records an event.

### `provider_documentation_page` (`ProviderDocumentationPage`)

One page of a set (spec: Documentation Page).

| Field | Column | Type | Rules |
|---|---|---|---|
| `id` | `id` | UUID | |
| `documentation` | `documentation_id` | FK, not null | |
| `kind` | `kind` | varchar(32), not null | Enum `overview`, `resource`, `data_source`, `function`, `guide`, `ephemeral_resource`, `action`, `list_resource`. |
| `slug` | `slug` | varchar(255), not null | File name without extension, checked against `[A-Za-z0-9][A-Za-z0-9._-]*`. `index` for the overview. |
| `title` | `title` | varchar(255), not null | Frontmatter `page_title`, or the slug. |
| `subcategory` | `subcategory` | varchar(255) | Frontmatter `subcategory`. |
| `description` | `description` | varchar(1024) | Frontmatter `description`. |
| `content` | `content` | clob, not null | Markdown text without frontmatter. At most the page limit. |

- Constraint: unique `(documentation_id, kind, slug)`; this is also the lookup index.
- Permissions: read `team view provider documentation`; create and attribute update `NONE`; pages are deleted only with their set.
- The UI reads one page at a time with a filter on `kind` and `slug`. It never lists pages.

### `provider_publish_event` (`ProviderPublishEvent`)

Who did what to which provider and when (spec: Publish Record). Rows are never updated and are kept after the provider is deleted.

| Field | Column | Type | Rules |
|---|---|---|---|
| `id` | `id` | UUID | |
| `organization` | `organization_id` | FK, not null | |
| `action` | `action` | varchar(32), not null | Enum `provider_created`, `provider_deleted`, `version_verified`, `platform_published`, `platform_deleted`, `version_deleted`, `documentation_published`, `documentation_deleted`, `signing_key_added`, `signing_key_deleted`. |
| `providerName` | `provider_name` | varchar(32) | A name, not a foreign key, so the row survives a delete. |
| `versionNumber` | `version_number` | varchar(64) | |
| `detail` | `detail` | varchar(512) | For example the platform, the key id, or the page count. |
| `actor` | `actor` | varchar(128), not null | From the same source as `created_by`. |
| `createdDate` | `created_date` | datetime, not null | |

- Index: `(organization_id, provider_name, created_date)`.
- Permissions: read `team view provider publish event` (a new check: membership of a team of the organization, as for providers); create, update, delete `NONE`.

## Storage objects

Key: `providers/{organizationId}/{providerId}/{versionId}/{filename}`

| Object | Written when | Content type |
|---|---|---|
| `terraform-provider-{name}_{version}_SHA256SUMS` | the signature verifies | `text/plain` |
| `terraform-provider-{name}_{version}_SHA256SUMS.sig` | the signature verifies | `application/octet-stream` |
| `terraform-provider-{name}_{version}_{os}_{arch}.zip` | the package matches its checksum | `application/zip` |

Storage holds only verified files. Objects are deleted by prefix only, for a whole version or provider. The manifest file is read for `protocols` and is not stored. Documentation is not stored in object storage.

## Validation rules by requirement

| Requirement | Rule | Where |
|---|---|---|
| FR-001, FR-002 | `hosted` set at creation, immutable, excludes `imported`; name unique and, for a hosted provider, immutable | provider hook and permissions |
| FR-003 | version is a semantic version; `protocols` from the manifest or `5.0` | publish service |
| FR-008 | package SHA-256 equals its `SHA256SUMS` entry | publish service |
| FR-009 | signature verifies against a registered key; `version.signing_key_id` set | publish service |
| FR-010 | first checksums file is kept; packages pinned by it | publish service |
| FR-011 | registry lists `verified` versions with at least one implementation | registry `ProviderServiceImpl` |
| FR-013 | armor parses as one public key; private key refused | signing key hook |
| FR-014 | key in use cannot be deleted | signing key hook and foreign key |
| FR-018 | `canManageProvider` on the organization; internal tokens refused | publish controller, Elide checks |
| FR-026, FR-041 | size limits on stream and `Content-Length` | publish controller |
| FR-039 | set replaced in one transaction; event recorded | documentation service |
| FR-040 | documentation of a removed version is not readable | documentation read check |

## Generated artifacts

After the entity and Liquibase changes: regenerate `ui/src/domain/generated/resource-model.json` with `ResourceModelExportTest` (`-Dapi.model.update=true`), then `ui/src/domain/generated/apiResources.ts` with `yarn api-types:generate`, and commit both.
