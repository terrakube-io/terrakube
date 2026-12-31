# Registry caching and revalidation

The registry answers module and provider lookups from short-lived server caches and lets clients revalidate metadata with `ETag` and `If-None-Match`. This page lists what is cached, for how long, and how fresh a response can be.

## Server caches

Each registry replica keeps its own in-memory caches.

| Cache | Holds | Lifetime |
| --- | --- | --- |
| Module versions | Version list of one module | `ModuleVersionsCacheTtlSeconds`, default 600 s |
| Module download path | Resolved path of the archive of one commit | 10 min |
| Module version | Status, tag and commit of one module version, and the folder of its module | 30 s |
| Module details | Parsed inputs, outputs and resources of one archive | 10 min |
| Provider versions | Version list and platforms of one provider | `ProviderCacheTtlSeconds`, default 60 s |
| Provider file information | Download details of one provider version, os and arch | `ProviderCacheTtlSeconds`, default 60 s |
| Provider warnings | Deprecation notice of one provider | 10 min |
| Organization id | Organization name to id | 60 s (not configurable) |

A missing organization is never cached, so it is looked up again on the next request. Each cache holds at most 1000 entries (10000 for single module versions).

## Picking up new releases

After a module or provider changes, the API records its address in a short-lived
Redis list. Each registry replica with cached entries checks the API every three
seconds. A matching entry gets a new cache key, so even an older request still
in flight cannot refill the current cache with a stale result. Moving a module
or provider between organisations refreshes both addresses after commit, even
if its name also changes.

This is best effort. If Redis or the API is unavailable, publication can still
complete and the normal cache lifetimes apply. A replica that misses the retained
history (256 changes, expiring after 15 idle minutes) discards its previous lookup
keys. No registry replica needs direct Redis access or new credentials.

Upgrade the API first. Until both services are upgraded, allow the full cache
lifetime after publishing. To adjust polling, set
`io.terrakube.registry.change-feed.interval-seconds` on the registry to a positive
number of seconds. Set `io.terrakube.registry.change-feed.enabled=false` to use
expiry alone. These settings do not affect authorization or client-side caches.

## Moving a Git tag

Treat a published version as immutable. If a tag moves, the next successful
module refresh records the new commit and notifies the registry. Downloads
use the archive for that commit. If the tag moves back, the registry can
reuse the earlier archive. See [When a tag moves](#when-a-tag-moves) below
for timing and storage costs.

Publish a new version and update the version constraint to distribute a fix.
For example, publish `1.0.1` instead of moving `v1.0.0`.

## HTTP revalidation

The registry sends an `ETag` on successful `GET` responses of the discovery, module, provider and readme endpoints. A request with a matching `If-None-Match` gets `304 Not Modified` without a body. Terraform and OpenTofu do not send `If-None-Match`, so their behavior is unchanged; the headers help browsers, proxies and other clients.

| Response | `Cache-Control` | Other headers |
| --- | --- | --- |
| Module versions, module details, readme | `no-cache, private` | `ETag`, `Vary: Authorization` |
| Provider versions and provider download details | `no-cache, private` | `ETag`, `Vary: Authorization` |
| `/.well-known/terraform.json` | `max-age=300, public` | `ETag` |
| Module `/download` (carries a download ticket) | `no-store` | no `ETag` |
| `module.zip` | `no-store` | no `ETag` |

* `no-cache, private` means a client may keep the response but must revalidate it before reuse, and shared caches must not store it.
* The `ETag` filter runs after authentication and authorization. A `304` is only ever answered to a request that is allowed to read the resource, so an `ETag` learned under one `Authorization` header never produces a `304` for another.

## How fresh a response is

The `ETag` is computed over the response body, and the body comes from the server caches above. Revalidation therefore never shows data fresher than the cache behind it:

* A module version list can be up to `ModuleVersionsCacheTtlSeconds` (600 s by default) behind, on each replica. A removed version stops being downloadable within 30 s, and the replica that serves such a request drops its cached list.
* A provider version list or download detail can be up to `ProviderCacheTtlSeconds` (60 s by default) behind. That works both ways: a new version can take that long to appear, and a removed version can still be listed and its download details served for that long.
* Renaming or recreating an organization can serve the old id for up to 60 s.

## When a tag moves

The registry stores the `module.zip` of a version under the id of the version row, its commit and the module folder. When the [module refresh](module-version-refresh.md) finds that a tag points at another commit, or that a deleted tag was created again, the version has another path. The next download packs the ZIP if it is missing. Each replica sees the change within 30 seconds, because it caches the version for that long.

* While it packs, the registry checks that the tag it cloned is at the recorded commit, and afterwards that the version still has that commit. A slow clone of the old commit is therefore not served, whenever it finishes.
* When the tag of an active version is deleted, its downloads answer `404`, also while the archive is still in storage.
* The registry keeps one ZIP for each packed commit and folder until the version row is deleted. Repeated moves to new commits increase storage use. If a tag moves back, the original ZIP remains available even if the version is later deprecated and its tag disappears.
* When a refresh deletes an active version, an API Quartz job removes all archives for that row. It retries storage failures every 10 minutes for six hours. A clone that finishes after cleanup can leave an unused ZIP.
* If a tag moved and the refresh has not seen it yet, a version whose archive is stored is served as before. A version that still has to be packed answers `503` until the next refresh; use **Check for new versions** to start one.
* A version without a full commit id is packed without the check.
* A download that is under way while the archive is deleted can fail. Run `terraform init` again.
* When the last tag of a repository is deleted, nothing is deleted: a repository without tags counts as a failed refresh.

## Module download counts

Each registry replica counts module downloads in memory and writes them to the API every `DownloadCountFlushIntervalSeconds` (30 s by default): one read and one update per downloaded module, however many downloads it had. Before, every download cost one read and one update. The count on the module page can therefore lag by up to one interval.

The count is a display figure and can come out a little low:

* A graceful shutdown writes the pending counts, for at most 10 seconds (plus one API call timeout); counts it could not write in that time are dropped with a warning. A registry that is killed (`SIGKILL`, out of memory) loses up to one interval of its counts.
* The update is a read followed by a write of the new total. When two replicas write the same module at the same moment, one overwrites the other and up to one interval of that replica's counts is lost.
* When the API is unreachable, the counts are kept and retried on the next interval. Counts for a module or organization that was deleted are dropped.

## Configuration

| Setting | Environment variable | Default |
| --- | --- | --- |
| `io.terrakube.registry.moduleVersionsCacheTtlSeconds` | `ModuleVersionsCacheTtlSeconds` | `600` |
| `io.terrakube.registry.git.timeoutSeconds` | `RegistryGitTimeoutSeconds` | `120` |
| `io.terrakube.registry.providerCacheTtlSeconds` | `ProviderCacheTtlSeconds` | `60` |
| `io.terrakube.registry.download-count.flush-interval-seconds` | `DownloadCountFlushIntervalSeconds` | `30` |

`RegistryGitTimeoutSeconds` is the JGit transport timeout for module clones and tag lookups: how long one network operation may wait on a silent Git host. `0` turns it off. It does not limit the whole clone or lookup. Retries can extend the wait, and SSH authentication has its own timeout, which applies even when this one is `0`.

The cache lifetimes must be at least 1. Lower values make new versions show up sooner and increase the load on the API.

## Upgrade notes

Upgrade the API before the registry. The migration records each existing module version’s location, row ID, commit and folder in `module_version.legacy_archive_key`. New rows have no key. The migration reads metadata only, so it cannot verify the contents of a ZIP that was already stale before the upgrade.

The first download repacks the version if its new archive is missing. If repacking fails for a deprecated version, the registry can use the old ZIP only when the recorded key still matches. A moved tag, changed folder, replacement row or missing key prevents fallback even while cleanup is pending. If you rely on a deprecated version whose tag is gone, check its archive before upgrading and test a clean install afterwards. Restore the original tag at its recorded commit if repacking is required.

### Other changes
* Responses carry the new headers and provider lookups are cached for 60 s.
* Download counts are written every 30 s instead of on each download. `DownloadCountExecutorCorePoolSize`, `DownloadCountExecutorMaxPoolSize` and `DownloadCountExecutorQueueCapacity` are no longer read and can be removed.
* On startup the API adds two indexes: `idx_team_organization_id` on `team(organization_id)`, used by permission checks, and `idx_federated_issuer_url` on `federated(issuer_url)`, used to look up federated credentials on each request. Both tables are small, so the migration is quick. An index of the same name that was added by hand is kept.
* Listing provider versions loads the platforms of up to 100 versions in one query instead of one query per version.
