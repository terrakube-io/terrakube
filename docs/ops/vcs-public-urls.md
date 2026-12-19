# Public URLs for VCS connections

OAuth callbacks and webhooks each default to the API base URL. You can override either one independently.

## OAuth callbacks

Set `TerrakubeVcsPublicUrl` (`io.terrakube.vcs.public-url`) to an HTTP or HTTPS base URL with an optional path prefix. For example, `https://oauth.example.com/prod/` produces `https://oauth.example.com/prod/callback/v1/vcs/<callback-id>`.

Before changing the setting, configure the proxy to strip any path prefix so `/callback/v1/vcs/*` reaches the API (or `/api/callback/v1/vcs/*` in single-domain mode), and update the callback registered with each OAuth provider. Keep the existing callback ID. Terrakube does not update provider registrations automatically.

## Webhooks

Set `TerrakubeWebhookPublicUrl` to route webhooks through a separate relay. Forward `/webhook/v2/*` and, if enabled, `/webhook/v1/*` under the configured prefix. The relay only needs to handle OAuth callbacks if you also point the VCS callback URL at it.
