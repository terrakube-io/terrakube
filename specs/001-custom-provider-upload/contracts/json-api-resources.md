# Contract: JSON:API resources and UI routes

Resources are served by Elide at `/api/v1` and `/graphql/api/v1`. Field details are in [data-model.md](../data-model.md). This file states what a client may do.

## Resources

| Resource (type) | Path under `/api/v1/organization/{orgId}` | Read | Create | Update | Delete |
|---|---|---|---|---|---|
| `provider` | `/provider` | view providers | manage providers; `hosted` may be set here | manage providers; `hosted` never; for a hosted provider only `description` | manage providers; a provider is deleted with all its versions and platforms, and a hosted one also with its files and documentation |
| `version` | `/provider/{id}/version` | view providers | manage providers; refused for a hosted provider (`403`) | manage providers; for a hosted provider only `status`, `deprecationMessage`, `protocols` | manage providers; a version is deleted with its platforms, and a hosted one also with its files and documentation |
| `implementation` | `/provider/{id}/version/{id}/implementation` | view providers | as today; refused for a hosted provider for every caller | as today; refused for a hosted provider for every caller | as today; for a hosted provider managers only. The platform is no longer offered; its stored file is removed when the version is deleted. |
| `provider_signing_key` | `/providerSigningKey` | view providers | manage providers; body `{ asciiArmor, description? }` | manage providers; `description` only | manage providers; refused while versions use the key (`409`, names the versions) |
| `provider_documentation` | `/provider/{id}/version/{id}/documentation` | view providers; never for a version with status `removed` | never (publish endpoint) | never | manage providers |
| `provider_documentation_page` | `.../documentation/{id}/page` | as its set | never | never | never (removed with the set) |
| `provider_publish_event` | `/providerPublishEvent` | members of the organization's teams | never | never | never |

- "view providers" and "manage providers" are the existing team rules (`TeamViewProvider`, `TeamManageProvider`). Each new resource gets checks of its own type; an existing check cannot be reused on another entity. New check names use words separated by spaces: `team view provider signing key`, `team manage provider signing key`, `team view provider documentation`, `team manage provider documentation`, `team view provider publish event`, and `provider is not hosted` (one per entity it guards).
- The registry service token may read `provider_signing_key`, as it reads the other provider resources. It gets no new write access.
- Server-set fields (`version.verified`, `version.signingKey`, `implementation.sizeBytes`, all derived key fields) are read-only for every client.

## Requests the UI and pipelines make

| Purpose | Request |
|---|---|
| Create a custom provider | `POST /provider` with `{ name, description, hosted: true }` |
| Register a signing key | `POST /providerSigningKey` with `{ asciiArmor }`; the response carries `keyId` and `fingerprint` |
| Versions with platforms | `GET /provider/{id}?include=version,version.implementation,version.signingKey` |
| Deprecate or remove a version | `PATCH /provider/{id}/version/{id}` with `{ status, deprecationMessage }` |
| Navigation of a version's documentation | `GET /provider/{id}/version/{id}/documentation?fields[provider_documentation]=navigation,pageCount,updatedDate,updatedBy` |
| One page | `GET .../documentation/{id}/page?filter[provider_documentation_page]=kind==resource;slug==widget` |
| Activity of a provider | `GET /providerPublishEvent?filter[provider_publish_event]=providerName==internal&sort=-createdDate` |

## UI routes

| Route | Screen |
|---|---|
| `/organizations/:orgid/registry?tab=providers` | Existing list. New "Publish provider" action for users who may manage providers. Custom providers carry a "Custom" label. |
| `/organizations/:orgid/registry/providers/:providerid` | Existing details page. For a hosted provider: overview with the usage snippet, a versions table (platforms, size, publisher, time, status, signing key), "Publish version", "Upload documentation", activity. |
| `/organizations/:orgid/registry/providers/:providerid/docs/:version?/:kind?/:slug?` | Documentation reader. Without `:version` it opens the latest published version (verified, with at least one platform, not removed); if that version has no documentation the reader says so and offers the other versions. Without `:kind` it opens the overview, or the first page if there is none. This address is the shareable link (FR-035). |
| `/organizations/:orgid/settings/provider-signing-keys` | New settings tab under "Security": list, add, describe, and delete signing keys. |

The three provider routes share one page handle so that switching version or page does not remount the screen. They are declared before the catch-all `/organizations/:orgid/registry/:id`.

## Documentation rendering rules (UI)

- Pipeline: `react-markdown` with `remark-gfm`, `rehype-raw`, `rehype-sanitize`, in that order.
- A link whose target is another page of the set (`../resources/widget.md`, `widget`, `/docs/resources/widget`) becomes a link to that page for the same version. A target that is not in the navigation opens a "page not found" state inside the reader.
- Other links: only `http`, `https`, `mailto`, and `#` targets are kept; external links open in a new tab with `rel="noopener noreferrer"`.
- An image with a relative source is replaced by its alternative text.
- A paragraph that starts with `->`, `~>`, or `!>` is shown as a note, a caution, or a warning.
- Each code block has a copy button.
