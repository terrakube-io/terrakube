# Public VCS webhooks with a private API

Set `TerrakubeWebhookBaseUrl` on the API when VCS providers need a public
webhook endpoint but users and executors use a private API:

```text
TerrakubeHostname=private-api.example.com
TerrakubeWebhookBaseUrl=https://hooks.example.com
```

Terrakube registers VCS webhooks under the second URL. State, logs, uploads,
API clients and the dynamic credential issuer keep their existing settings.
The setting applies to GitHub, GitLab, Bitbucket and Azure DevOps webhook URL
generation. It does not change OAuth callbacks or publish additional routes.

The base must be an absolute HTTP(S) URL without credentials, a query or a
fragment. Trailing slashes are removed. A path prefix is accepted, but this
setting does not add routes for that prefix. The proxy in front of the hooks
host must strip it before forwarding to Terrakube. For example, with a base of
`https://hooks.example.com/foo`, forward `/foo/webhook/v2/...` as
`/webhook/v2/...`.

The one native prefix is `/api` in single-domain mode, when `TerrakubePublicUrl`
is set. In split-domain mode, the proxy must strip `/api` too. Leave the webhook
base unset to retain the existing split-domain or single-domain API URL behavior.

With an explicit override, GitHub hook synchronization reads the registered
URL. If it already matches, the PATCH updates only the event list and active
status; it sends no `config`. If the URL differs, Terrakube updates it while
keeping the hook ID, signing secret and TLS settings. A recreated hook uses
the same configured URL and stored secret. Without an override, existing
GitHub hook URLs are not read or rewritten.

After deploying the setting, save the webhook settings again in Terrakube and
verify the URL and a GitHub delivery. Changing configuration alone does not
update a remote hook until its synchronization runs. Keep webhook signature
verification enabled and expose only the routes required by your VCS provider.
