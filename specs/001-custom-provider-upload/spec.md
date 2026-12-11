# Feature Specification: Custom Provider Upload to the Private Registry

**Feature Branch**: `001-custom-provider-upload`

**Created**: 2026-12-10

**Status**: Draft

**Input**: User description: "я хочу добавить возможность загрузки самописные провайдеров в регистри" (I want to add the ability to upload self-written providers to the registry)

## Background

Terrakube's private provider registry can list a provider today, but it never holds the provider's files. A provider is either imported from a public registry or registered by hand with links to files hosted somewhere else. A team that writes its own provider must therefore run separate file hosting, keep its links in step with the registry, and keep that hosting reachable from every place where Terraform or OpenTofu runs.

This feature lets a team upload the release files of a provider it built itself. Terrakube stores them, checks them, and serves them to Terraform and OpenTofu. The team can also upload the provider's documentation with each version, and members read it in the Terrakube UI.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - Publish a custom provider release and install it (Priority: P1)

A platform engineer has built a release of the organization's own provider: one package per operating system and architecture, a checksums file, and a signature for the checksums file. They register the public half of their signing key in their Terrakube organization once. Then they create the provider, create a version, and upload the files. Once the upload is complete, any workspace in the organization, and any member working on their own machine, installs the provider with a normal `init`.

**Why this priority**: This is the feature. Without it a custom provider cannot be used through Terrakube unless its files are hosted elsewhere.

**Independent Test**: Build a small provider for two platforms, publish version 1.0.0 to an organization, then run `init` and `plan` for a configuration that requires that provider at that version, once in a Terrakube workspace and once on a member's machine. Both must install the uploaded package and nothing outside Terrakube must be contacted for the provider.

**Acceptance Scenarios**:

1. **Given** a member who may manage providers and an organization without a provider named `internal`, **When** they create the custom provider `internal`, **Then** it appears in the organization's provider list marked as uploaded, with no versions, and is not scheduled for refresh from any public registry.
2. **Given** the custom provider `internal`, **When** the member creates version `1.0.0` and uploads the checksums file, its signature, and the `linux/amd64` package, **Then** version `1.0.0` is listed for `linux/amd64` and a workspace running on `linux/amd64` installs it during `init`.
3. **Given** version `1.0.0` with only `linux/amd64` uploaded, **When** a member on `darwin/arm64` runs `init`, **Then** the install fails with the standard "no package for this platform" message, and succeeds after the `darwin/arm64` package is uploaded.
4. **Given** a package whose content does not match its entry in the checksums file, **When** it is uploaded, **Then** the upload is rejected with a message that names the file and the mismatch, and the platform is not offered to anyone.
5. **Given** a version whose files are still being uploaded, **When** a consumer lists versions or runs `init`, **Then** the consumer sees only platforms whose upload has finished and passed every check.
6. **Given** a version whose checksums file has been uploaded, **When** a signature is uploaded that was not made by a signing key registered in the organization, **Then** the signature is refused with a message that names the key it was made with, and the version stays unavailable to consumers.
7. **Given** a person who is not a member of the organization, **When** they request the provider's version list or any of its files, **Then** they receive nothing that reveals the files or their content.

---

### User Story 2 - Publish from a release pipeline (Priority: P2)

A provider maintainer releases from a pipeline. After the pipeline builds and signs the release, it publishes the version to Terrakube with a token and no human step. The files are uploaded as the release tooling produced them, with no renaming or repackaging.

**Why this priority**: Providers are released repeatedly and for many platforms. Publishing by hand each time does not last. The value is still delivered by Story 1 alone, so this comes second.

**Independent Test**: Run a scripted publish with a token that may manage providers, using the unmodified output directory of a standard provider release build with five platforms. The run must finish without prompts, and the version must then install on each of the five platforms.

**Acceptance Scenarios**:

1. **Given** a token that may manage providers in the organization and a release directory with five platform packages, **When** the pipeline publishes version `1.1.0`, **Then** all five platforms become installable without any interactive step.
2. **Given** a publish that was interrupted after three of five packages, **When** the pipeline runs the same publish again, **Then** the two missing packages are added, the three finished ones are left as they are, and the run ends successfully.
3. **Given** a token that may only view providers, **When** it attempts to publish, **Then** the attempt is refused and nothing is stored.
4. **Given** two pipelines that publish the same new version at the same time with different content, **When** both finish, **Then** every file of that version comes from exactly one of them, and the other pipeline is told that the version already exists.

---

### User Story 3 - Review and manage uploaded versions (Priority: P3)

A registry owner opens a custom provider in the Terrakube UI. They see every version, which platforms each version covers, who published it and when, and the configuration snippet a consumer needs. They can upload a missing platform, deprecate a version with a message, and delete a version or the whole provider.

**Why this priority**: Management keeps the registry usable over time, but a first release can be published and consumed without it.

**Independent Test**: With a provider that has two published versions, use only the UI to add a platform to one version, deprecate the other with a message, and delete the provider. Check after each step that consumers see the change and that deleted files can no longer be downloaded.

**Acceptance Scenarios**:

1. **Given** a custom provider with versions, **When** a member opens it, **Then** each version shows its platforms, publisher, publish time, and status, and the page shows how to reference the provider in a configuration.
2. **Given** version `1.0.0` without a `windows/amd64` package, **When** a manager uploads that package and it matches the version's checksums file, **Then** `windows/amd64` becomes installable and existing platforms are unchanged.
3. **Given** a published version, **When** a manager deprecates it with a message, **Then** consumers still install it and see the message as a warning.
4. **Given** a published version, **When** a manager deletes it and confirms, **Then** it disappears from the version list and its stored files can no longer be downloaded.
5. **Given** a published platform package, **When** anyone tries to upload different content for the same version and platform, **Then** the upload is refused and the published file is unchanged.

---

### User Story 4 - Read the provider's documentation in Terrakube (Priority: P3)

A publisher uploads the documentation of a version together with its release: the overview page and the pages for resources, data sources, functions, and guides, as the standard provider documentation tooling generates them. A developer in the organization opens the provider in the Terrakube UI, picks a version, and reads how to configure the provider and use each resource, without access to the provider's source repository.

**Why this priority**: A custom provider has no public documentation site, so without this its users depend on the source repository or on asking the authors. The provider can still be published and installed without it, so it does not come before Stories 1 and 2.

**Independent Test**: Publish a version with a documentation set that has an overview, three resources, two data sources, and one guide. As a member who may only view providers, open the provider in the UI, reach every page through the navigation, follow a link from one page to another, switch to an older version, and confirm the pages shown are those of that version.

**Acceptance Scenarios**:

1. **Given** a version published with documentation, **When** a member opens the provider in the UI, **Then** they see the overview page of the latest version and a navigation that groups the remaining pages into resources, data sources, functions, and guides.
2. **Given** a documentation page with headings, tables, lists, notes, and configuration examples, **When** it is shown, **Then** each is rendered as formatted content, and each example can be copied in one action.
3. **Given** a page that links to another page of the same documentation set, **When** the reader follows the link, **Then** the linked page opens in the Terrakube UI for the same version.
4. **Given** versions `1.0.0` and `1.1.0` with different documentation, **When** the reader switches the version, **Then** the navigation and pages are those of the chosen version, and the address of the page can be shared and opens the same page and version.
5. **Given** a version published without documentation, **When** a member opens it, **Then** the UI says that this version has no documentation, and the version installs as usual.
6. **Given** a documentation page that contains scripts or other active content, **When** it is shown, **Then** that content does not run and the rest of the page is readable.
7. **Given** a published version with a mistake in its documentation, **When** a manager uploads a corrected documentation set for that version, **Then** readers see the corrected pages, and the version's packages, checksums, and signature are unchanged.
8. **Given** a release pipeline whose release directory contains the generated documentation, **When** it publishes the version, **Then** the documentation is published with it, with no extra manual step.

---

### Edge Cases

- A package exceeds the size limit: the upload is refused with a message that states the limit, and nothing partial stays visible.
- The connection drops mid-upload: the platform stays unavailable, the publisher can upload again, and no consumer ever receives a truncated file.
- The uploaded file is not a provider package (wrong name pattern, not an archive, name does not match the provider, version, or platform it is uploaded for): refused with a specific reason.
- The checksums file has no entry for an uploaded package, or lists packages that are never uploaded: packages without an entry are refused; listed but missing platforms are simply not offered.
- The version is not a valid semantic version, or the operating system or architecture is not a recognized value: refused before any file is accepted.
- The files of a version arrive in another order than checksums file, signature, packages: the file that came too early is refused with a message that says which file is expected first.
- A custom provider is created with the name of a provider that already exists in the organization (imported or custom): refused, because the name is the provider's address.
- A deleted version number is published again with different content: allowed, so that a broken release can be replaced, but the UI warns that consumers who locked the old content will get a checksum error until they update their lock file.
- A manager deletes a version that workspaces still use: the UI warns that those workspaces will fail at `init`, and suggests deprecation first.
- File storage is unavailable during an upload or a download: the publisher or consumer gets a clear temporary error, and no version is left half visible.
- An organization uses the provider network mirror in "mirror only" mode: uploaded custom providers are not served by the mirror (see Assumptions), and the documentation says how to make them installable in that mode.
- A documentation set has no overview page: the pages are still listed and readable, and the UI opens the first available page.
- A documentation file is not in the expected layout, is not text, or its title and category cannot be read: that file is refused or skipped with a message that names it, and the remaining pages are published. A documentation problem never blocks the packages of a version.
- A documentation set, or one page, exceeds the size limit: refused with a message that states the limit.
- A page links to a page that does not exist in the set: the link is shown, and following it leads to a "page not found" message inside the provider's documentation, not to an error page.
- A page refers to an image stored next to the documentation files: the image is not shown and its alternative text is shown instead (see Assumptions).
- A version is marked removed or is deleted: its documentation is no longer shown; a deprecated version's documentation stays readable with the deprecation message above it.
- A signing key that published versions depend on is deleted: refused, with the list of versions, because those versions would stop installing.
- A publisher's private key is lost or exposed: the organization registers a new key and signs later releases with it; earlier versions keep the key they were published with until a manager deletes them.
- A member of organization A uses a valid token to publish to, or download from, organization B: refused.

## Requirements *(mandatory)*

### Functional Requirements

**Publishing**

- **FR-001**: Members who may manage providers MUST be able to create a custom provider in their organization with a name and an optional description.
- **FR-002**: System MUST distinguish custom (uploaded) providers from providers imported from a public registry, show the difference wherever providers are listed, and never refresh a custom provider from a public registry.
- **FR-003**: Publishers MUST be able to create a version of a custom provider, identified by a semantic version number, and state which provider protocol versions it supports.
- **FR-004**: Publishers MUST be able to upload, for a version, one package per platform (operating system and architecture), the checksums file for the release, and the signature of that checksums file.
- **FR-005**: System MUST store uploaded files itself and serve them to consumers itself, so that no file hosting outside Terrakube is needed.
- **FR-006**: System MUST accept release files as standard provider release tooling names and lays them out, without requiring the publisher to rename or repackage them.
- **FR-007**: Publishers MUST be able to add packages for more platforms to an existing version at any time, provided each package matches the version's checksums file.

**Integrity and trust**

- **FR-008**: System MUST verify every uploaded package against its entry in the version's checksums file and refuse a package that does not match or has no entry.
- **FR-009**: The publisher signs each release. System MUST treat a version as published only after the signature of its checksums file has been verified against a public signing key registered in the organization; until then no file of the version is offered to consumers. System MUST hand that public key to Terraform and OpenTofu so that they can check the release at install time. Terrakube MUST NOT hold or ask for a private signing key.
- **FR-010**: System MUST treat a published file as immutable: once a platform package, checksums file, or signature is published, its content cannot be replaced except by deleting the version.
- **FR-011**: System MUST offer a platform to consumers only after its package is completely stored and has passed every check, and MUST NOT list a version that has no such platform.

- **FR-012**: Members who may manage providers MUST be able to register, list, and delete public signing keys for their organization, in the UI and non-interactively. Each key shows its identifier and when and by whom it was added.
- **FR-013**: System MUST refuse to register something that is not a valid public signing key, and MUST refuse a private key with a message that says a private key was submitted.
- **FR-014**: System MUST refuse to delete a signing key while published versions depend on it, and MUST name those versions.

**Consuming**

- **FR-015**: Terraform and OpenTofu MUST be able to install an uploaded provider through the standard provider install flow, using the provider's address in the Terrakube registry and the user's Terrakube login, with no other client configuration.
- **FR-016**: Runs in workspaces of the owning organization MUST be able to install the organization's uploaded providers without any credentials set up by the workspace's users.
- **FR-017**: Consumers MUST be able to produce lock file entries for every platform a version covers, so that one lock file works on all of them.

**Access control**

- **FR-018**: Only members who may manage providers in the organization MUST be able to create a custom provider, publish versions, upload files, change a version's status, or delete versions and providers.
- **FR-019**: Only members of the owning organization, and runs of that organization, MUST be able to list an uploaded provider's versions and obtain download locations for its files. A download location MUST be issued only to such a caller, MUST be valid for one file only, and MUST stop working after a time limit that operators can set (5 minutes by default). Terraform and OpenTofu fetch files without credentials, so the location itself is the proof of authorization while it is valid.
- **FR-020**: A token MUST NOT be usable to publish to, or read from, an organization other than the one it is authorized for.

**Management**

- **FR-021**: Users MUST be able to create custom providers, create versions, and upload files in the Terrakube UI, and see upload progress and the result for each file.
- **FR-022**: System MUST offer a documented, non-interactive way to publish a version with a token, suitable for a release pipeline, in which repeating an interrupted publish completes it without error.
- **FR-023**: The UI MUST show, for each version of a custom provider, the covered platforms, the status, who published it, and when.
- **FR-024**: Managers MUST be able to mark a version of a custom provider as deprecated with a message, or as removed, with the same effect on consumers as for imported providers.
- **FR-025**: Managers MUST be able to delete a version or a whole custom provider, after a confirmation that names the consequences. Deleting MUST remove the stored files. After a delete no new download location is issued, and a location issued earlier stops working when it expires or when the files are removed, whichever comes first.
- **FR-026**: System MUST refuse a single file larger than a limit that operators can set, and MUST state the limit in the refusal.
- **FR-027**: Every refusal of a publish or an upload MUST say which file or value was refused and why, in terms the publisher can act on.
- **FR-028**: System MUST record who published or deleted each version and when.
- **FR-029**: The feature MUST work in every registry storage configuration that Terrakube supports.
- **FR-030**: Documentation MUST describe how to build a release that can be published, how to publish it from the UI and from a pipeline, and how consumers reference and install the provider.

**Provider documentation**

- **FR-031**: Publishers MUST be able to upload a documentation set for a version of a custom provider, in the UI and as part of a non-interactive publish, in the layout that standard provider documentation tooling generates, without converting it.
- **FR-032**: Documentation MUST be optional. A version without documentation MUST publish and install exactly like one with documentation, and a fault in the documentation MUST NOT prevent the version's packages from being published.
- **FR-033**: The UI MUST show the documentation of a custom provider: an overview page and a navigation that groups the other pages by kind (resources, data sources, functions, guides, and any further kind the standard layout defines), using each page's own title and category.
- **FR-034**: The UI MUST render documentation pages as formatted content, including headings, lists, tables, notes, links, and configuration examples with a one-action copy.
- **FR-035**: Readers MUST be able to choose the version whose documentation they read. The latest published version MUST be shown by default; if it has no documentation the reader says so and offers the other versions. Every page of every version MUST have an address that can be shared.
- **FR-036**: Links between pages of one documentation set MUST open the target page in the UI for the same version. Readers MUST be able to narrow the navigation by typing part of a page name.
- **FR-037**: Documentation content MUST NOT be able to run active content in the reader's browser or act with the reader's access to Terrakube.
- **FR-038**: Documentation MUST be readable only by members who may view providers in the owning organization.
- **FR-039**: Managers MUST be able to replace or delete the documentation set of a published version without changing its packages, checksums file, or signature. System MUST record who replaced it and when.
- **FR-040**: Deleting a version or a provider MUST delete its documentation. Documentation of a removed version MUST NOT be shown.
- **FR-041**: System MUST refuse a documentation set or a single page larger than limits that operators can set, and MUST state the limit in the refusal.

### Key Entities

- **Custom Provider**: A provider owned by one organization and published by its members, as opposed to one imported from a public registry. Has a name that is unique in the organization, a description, and versions.
- **Provider Version**: One release of a custom provider. Has a semantic version number, supported protocol versions, a status (active, deprecated, removed) with an optional message, a publisher, and a publish time. Holds one checksums file, its signature, and one or more platform packages.
- **Platform Package**: The installable archive of a version for one operating system and architecture. Has a file name, a size, a checksum, and an upload state (in progress, published, refused).
- **Checksums File and Signature**: The list of checksums of all packages of a version, and the signature that lets a client confirm the list is authentic.
- **Signing Key**: The public half of a key a publisher signs releases with. Belongs to one organization, has an identifier, and records who registered it and when. Every published version refers to the key its signature was made with. The private half never leaves the publisher.
- **Documentation Set**: The documentation of one provider version. Optional. Holds pages, and records who uploaded it and when. Unlike the packages of a version, it can be replaced after publishing.
- **Documentation Page**: One page of a documentation set. Has a kind (overview, resource, data source, function, guide), a title, an optional category used for grouping, and formatted text content.
- **Publish Record**: Who published or deleted which version, and when.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: A publisher with a finished release for five platforms makes it installable through the UI in under 5 minutes, without help.
- **SC-002**: A release pipeline publishes a ten-platform release with no human step in under 10 minutes.
- **SC-003**: Every published version installs with a standard `init` on every platform it covers, with both Terraform and OpenTofu, in Terrakube workspaces and on members' machines, with no manual step other than logging in.
- **SC-004**: 100% of uploads whose content does not match the release checksums are refused before any consumer can receive them.
- **SC-005**: Nobody outside the owning organization can list an uploaded provider's versions or obtain a download location for its files, and a download location that leaks stops working within 5 minutes with default settings.
- **SC-006**: Packages of up to 500 MiB each can be published and installed.
- **SC-007**: An organization that hosts its custom provider files outside Terrakube today can turn that hosting off after moving its releases, with no change to how its configurations reference the provider other than the address.
- **SC-008**: A member finds and opens the page of a named resource of a custom provider in under 30 seconds, starting from the organization's provider list.
- **SC-009**: 100% of the pages of a documentation set generated by the standard provider documentation tooling are reachable through the navigation and shown with their formatting intact.
- **SC-010**: A documentation page opens in under 2 seconds for a provider with 500 pages.
- **SC-011**: 0 cases in which uploaded documentation runs active content in a reader's browser.
- **SC-012**: At least 90% of refused uploads are corrected by the publisher on the next attempt using only the refusal message.

## Assumptions

- The feature extends the existing private provider registry. Providers imported from public registries keep working exactly as they do today.
- Publishers build, package, and sign their providers themselves, with a key they generate and keep. Terrakube does not sign releases and does not store private keys. Signing by Terrakube is out of scope.
- A signing key belongs to one organization and can sign any of its custom providers.
- Building a provider from source inside Terrakube, or publishing straight from a version control repository, is out of scope.
- Release files follow the standard provider release layout and naming that common provider release tooling produces.
- An uploaded provider belongs to one organization. Sharing one upload across organizations is out of scope; another organization publishes its own copy.
- Serving uploaded providers through the provider network mirror is out of scope. Organizations that run in "mirror only" mode are covered by documentation, not by new behavior.
- Uploaded files are kept until a manager deletes them. Storage quotas per organization and automatic clean-up of old versions are out of scope.
- The existing provider permissions (view and manage) and the existing user, team, and run tokens are reused. No new roles are introduced.
- The default size limit per file is 500 MiB; operators can change it.
- Documentation follows the standard provider documentation layout (an overview page plus pages per resource, data source, function, and guide, each with a title and an optional category) and is written as formatted text files.
- Documentation is shown for custom (uploaded) providers only. Imported providers keep their link to the public registry's documentation.
- Documentation can be corrected after a version is published, because it does not affect what is installed. Packages, checksums, and signatures stay immutable.
- Images stored next to the documentation files are not shown in this version; pages may link to images hosted elsewhere. Full-text search across page content is out of scope; the navigation can be narrowed by page name.
- The default limits are 20 MiB of page text for a documentation set and 1 MiB for a single page; operators can change them.
- Files are uploaded to the registry storage that the deployment already uses, in every supported storage configuration.
