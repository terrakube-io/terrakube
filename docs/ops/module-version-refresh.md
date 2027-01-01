# Module version refresh

The API reads the Git tags of every registry module and publishes each SemVer tag as a module version.
[Branch previews](module-previews.md) are published explicitly and keep their original archive
even if a tag later uses the same version.
A poller on every API replica does this for all modules. It is a plain scheduled task, not a Quartz job,
so replicas of an older release that share the database cannot stall it.
Releases before this one used one job per module; see [Upgrading](#upgrading).

## How a refresh runs

1. Every 2 seconds, each replica selects the modules that are due: `next_refresh` is empty (new or changed
   modules) or in the past. Empty ones go first. Modules of disabled organizations are skipped.
2. It claims each due module by writing a new `refresh_claim_id` and a lease expiry in `next_refresh`
   in one conditional update. Only one replica can claim a module at a time. Each replica claims
   as many modules as its refresh pool can take.
3. A pool thread runs one `ls-remote` per module. No database transaction is open during the read.
4. The worker records a result only if the claim ID and expiry still match. Expiry allows a replica
   to claim the module again. A new claim, a manual sync, a matching tag webhook or a source change
   invalidates the previous worker's result, even if the next claim has the same expiry.

A replica that dies during a refresh only delays its modules until their leases run out.

A new version is in the API as soon as its refresh finishes, but the registry caches each module's
version list for `ModuleVersionsCacheTtlSeconds` (600 s by default). That cache still bounds how soon a
refreshed or synced version reaches `terraform init`.

## Which version is latest

The registry prefers the highest stable version it still serves. For example,
`1.9.0` stays the default when you tag `2.0.0-rc.1`. A module with only
prereleases shows its most recent prerelease. Pin that exact version to try it.
If versions have equal precedence, the first spelling in case-sensitive lexical
order wins. For example, `1.0.0+build-a` wins over `1.0.0+build-b` regardless of
tag order. Removed versions never count. If there are no valid versions, the
module shows `Version pending`.

On upgrade to 2.35 the API recalculates this value from the stored versions,
including for modules with polling disabled. It does not fetch tags, change
version history or rewrite the versions pinned in workspaces.

## When a module is read next

After a successful read, the interval depends on when a new tag was last found
(`last_tag_detected_at`):

| Last new tag | Interval |
|---|---|
| Within `active-window-days` (30) | `active-interval-minutes` (15) |
| Within `idle-window-days` (90), or unknown | `idle-interval-minutes` (60) |
| Older | `dormant-interval-minutes` (360) |

After a failed read, the module is read again after `error-interval-minutes` (60). Every interval is
moved by up to `jitter` (15 %) either way, so modules do not refresh in lockstep.

A change to a module's source, VCS connection, SSH key or tag prefix makes it due at once, and so does
a tag webhook (see [Tag webhooks](#tag-webhooks)).

## Failures

A failed read is stored on the module (`lastRefreshError`, up to 1024 characters) with its cause:
`auth`, `not_found`, `timeout`, `no_tags` (the repository has no tags) or `other`. The module page shows
it as a warning until a read succeeds.

## Checking for new versions now

Choose **Check for new versions** on a module you manage. You can keep reading the current
version while the poller checks the repository. When the check finds a new release,
choose **View** to open it. If the page stops waiting, check **Last checked** before retrying.
The registry can take a little longer to serve a new release.

![Version 1.3.2 stays selected while the new 1.3.3 release is available to view](../images/registry/module-refresh.png)

The action queues a refresh through the API.

```text
POST /module/v1/organization/{organizationId}/module/{moduleId}/sync
```

The API answers `202 Accepted` and marks the module due for the next poll. The caller needs
permission to manage modules in the publishing organisation. Internal tokens are refused.

The response includes the module's `refreshRevision` when the API queues the check.
Each completed check advances it, including a failure. The page waits for a higher
revision before loading the result. Two checks can finish in the same second, so
`lastRefresh` is only used to display the time.

During an upgrade, update all API replicas before the UI. Older workers check only
the expiry, so the claim ID protects every refresh once the last old worker stops.
If an older API returns an empty response or finishes the check without advancing
the revision, reload the module page to see the result.

## Tag webhooks

A repository webhook that reports a new tag makes every module of that repository due, so the next
poll (within a few seconds) reads it. The webhook never reads tags itself, and polling keeps running as the
fallback for tags a webhook missed.

A module belongs to the repository when its source, normalized the same way as workspace sources
(lowercase, without a trailing `/` or `.git`, without user info, without the Azure DevOps `_git`
segment), is the webhook's repository URL. A module with a tag prefix is only made due by tags that start
with that prefix. Sources in SSH form (`git@host:org/repo.git`) never match and rely on polling.

Receiving is always on. Tags arrive on the webhooks Terrakube already has for workspaces:

| Provider | Shared repository webhook | Per-workspace webhook |
|---|---|---|
| GitHub | `push` of `refs/tags/*`, `create` of a tag, `release` created | `push` of `refs/tags/*`, `release` created |
| GitLab | `tag_push`, `release` created | `release` created |
| Azure DevOps | `git.push` of `refs/tags/*` | `git.push` of `refs/tags/*` |
| Bitbucket | none (no shared webhook) | `repo:push` with a tag |

Workspaces see tag events exactly as before: a tag push still reaches them as a push (or a release on
Azure DevOps and Bitbucket), and the module-only `create` and `tag_push` events never start a run.

GitHub sends no `push` or `create` event for tags when more than three are pushed at once. Those, and any
tag of a repository without a webhook, are found by polling.

### Registering webhooks for modules

With `webhook.enabled` (`ModuleRefreshWebhookEnabled`) set to `true`, a module with a GitHub, GitLab or
Azure DevOps connection also takes part in the shared repository webhook of its source:

- The webhook is created or updated when such a module is created, when its source or connection
  changes, and on **Check for new versions**. It is deleted only when no workspace and no such module
  uses the repository any more.
- On top of the workspace events it subscribes to tag events: `create` on GitHub, `tag_push_events` on
  GitLab and `git.push` on Azure DevOps.
- The module's connection needs permission to manage the repository's webhooks. When it does not, the
  sync fails with a logged error and the module keeps polling.

Bitbucket modules and modules without a VCS connection are not registered and rely on polling (or on a
per-workspace webhook of the same repository).

The setting is off by default. Turning it off later does not delete hooks that only modules use; remove
them on the provider if they are no longer wanted (their deliveries keep refreshing modules until then).
A hook shared with workspaces drops the tag subscription the next time a workspace webhook of that
repository is saved.

## Settings

All settings have the prefix `io.terrakube.api.module.refresh.`

| Setting | Environment variable | Default |
|---|---|---|
| `active-interval-minutes` | `ModuleRefreshActiveIntervalMinutes` | `15` |
| `idle-interval-minutes` | `ModuleRefreshIdleIntervalMinutes` | `60` |
| `dormant-interval-minutes` | `ModuleRefreshDormantIntervalMinutes` | `360` |
| `active-window-days` | `ModuleRefreshActiveWindowDays` | `30` |
| `idle-window-days` | `ModuleRefreshIdleWindowDays` | `90` |
| `error-interval-minutes` | `ModuleRefreshErrorIntervalMinutes` | `60` |
| `jitter` | `ModuleRefreshJitter` | `0.15` (at most `0.5`) |
| `lease-minutes` | `ModuleRefreshLeaseMinutes` | `5` |
| `executor.pool-size` | `ModuleRefreshExecutorPoolSize` | `4` |
| `executor.queue-capacity` | `ModuleRefreshExecutorQueueCapacity` | `16` |
| `webhook.enabled` | `ModuleRefreshWebhookEnabled` | `false` |

The lease must cover every refresh a replica has queued, each of which can take up to a minute (two
30-second Git timeouts). At startup the API raises `lease-minutes` to
`ceil(queue-capacity / pool-size) + 1` if it is lower, and logs a warning.

Throughput per replica is set by `pool-size` and the `ls-remote` time, not by the queue: about
`pool-size × 60 / seconds per ls-remote` modules a minute.
With the default 4 threads and 1 s reads that is about 240 a minute, enough for roughly 3600 modules on
the 15-minute interval; with 5 s reads it is about 48 a minute, or about 700 such modules. Watch
`module.refresh.lsremote.duration`. If `module.refresh.overdue.oldest.age.seconds` keeps growing, add
threads or replicas; every replica claims modules.

## Metrics

| Metric | Meaning |
|---|---|
| `module.refresh.overdue.count` | Modules that are due and not claimed yet. |
| `module.refresh.overdue.oldest.age.seconds` | How long the longest-waiting module has been due. New and changed modules count as 0. |
| `module.refresh.result{outcome,cause}` | Refreshes by `success`/`failure` and cause (`none` on success). |
| `module.refresh.lsremote.duration` | Time spent reading the tags of one repository. |

## Upgrading

- **Stop all old API replicas before the first upgraded API starts.** The migration backfills
  a fixed-length lookup key in `module.normalized_source` and indexes it for tag webhooks.
  Existing webhook URLs stay in place. An older API can
  change a module source without updating the index. Allow time and disk space for the index
  build. Once the new replicas are ready, push a matching tag to a test repository and check
  that the module refreshes. For modules with a tag prefix, include it in the test tag.
- **If you rolled back only the API images**, an older replica may have added a module or
  changed its source after the migration. A second upgrade skips the recorded backfill.
  Once all replicas are upgraded, check the modules created or edited during the rollback.
  For each one, save a temporary change to its description, then restore the original
  description and save again. A real edit recalculates the lookup key. Saving an unchanged
  source can skip that step. Verify with a matching tag push. If the affected modules are
  unknown, repeat the repair for all modules.
- **The fixed interval is gone.** `io.terrakube.api.module.refresh.interval` (`ModuleRefreshInterval`)
  is replaced by the activity-based intervals above. If it is still set, the API logs a deprecation
  warning at startup and keeps using it as the interval after a successful read (failures still use
  `error-interval-minutes`). Remove it to use the new intervals.
- **Recalculating defaults on 2.35.** Pause module and version changes and drain older API replicas
  before starting the first 2.35 replica. Wait for Liquibase to finish before resuming writes.
  If a concurrent edit caused a module to be skipped, make sure at least one upgraded API replica
  runs the poller (`io.terrakube.api.module.refresh.poller-enabled` defaults to `true`). Choose
  **Check for new versions** on the module. This only queues the check. Wait for a successful Git
  read and verify the default before disabling the poller again.
- **Existing modules start on the active interval.** The `2.35.0` database migration sets
  `last_tag_detected_at` to the upgrade time for every existing module, so they are read every 15
  minutes for the first 30 days, then fall back to 60 and 360 minutes unless a new tag shows up.
  Their `next_refresh` is empty, so they are all due right after the upgrade; the first polls work
  through them as fast as the pools allow.
- **Old per-module jobs are removed.** At startup the API deletes the stored `TerrakubeV2_ModuleRefresh_*`
  jobs of the old refresh job class. Module storage cleanup jobs now use the prefix
  `TerrakubeV2_ModuleDeleteStorage_`.
- **Tag webhooks.** Repositories whose shared webhook already includes `push` (GitHub, Azure DevOps)
  refresh their modules on tag pushes right after the upgrade, without any change on the provider. To
  register webhooks for modules, set `ModuleRefreshWebhookEnabled=true`; existing modules join on their
  next **Check for new versions** or source/connection change.
