# Project lifecycle regression test for #4034

Use a dedicated disposable Minikube profile named `tk-4034` provisioned with the Terrakube Minikube lab helper. The test inserts a new organization and deletes its payments project. It validates the helper's profile and namespace UID before writing. Run only in that lab. The remaining fixtures disappear with the profile.

Build the patched local API and executor and load them with the helper. Build the UI separately with Docker from the ui directory and load it with minikube image load. Set ui.image and ui.version to the local tag in TK_VALUES. Use the opt-in zero-secret Helm branch at a31ca0d with zero-secret disabled. The validated lab used PostgreSQL limits of 2 CPUs and 1536Mi. Wait for pod readiness and working sslip.io ingress with Dex and sample LDAP.

Run from the e2e directory with Node 22+, Chrome and kubectl on PATH.

```bash
export KUBECONFIG="${XDG_STATE_HOME:-$HOME/.local/state}/terrakube-minikube/tk-4034/kubeconfig"
npm ci
npx playwright test -c minikube/playwright.config.ts
```

Set CHROME_CHANNEL=chromium for an installed Playwright Chromium. Run one instance at a time. Capture test-results/*/evidence before rerunning or tearing down the profile. Do not share browser state, the lab credentials or raw failure logs. Use the lab helper's cleanup command with TK_PROFILE=tk-4034 and the same explicit profile argument.

## Project pages at scale (#4041)

Use a separate disposable `tk-4041` profile with the same lab setup and PostgreSQL limits above. Set
`TK_PROFILE=tk-4041` before setup. Deploy the baseline images and wait for API initialization to finish.
From `e2e`, run the following commands once for each build.

```bash
export KUBECONFIG="${XDG_STATE_HOME:-$HOME/.local/state}/terrakube-minikube/tk-4041/kubeconfig"
npx playwright test -c minikube/playwright-4041.config.ts
```

The scenario checks the profile owner and namespace UID before writing. It seeds a dedicated organization once
and reuses it after deploying the candidate images. Keep the chart, browser, lab resources and test data fixed.

Before replacing the API, temporarily disable only the synthetic organization `scale-4041` in the disposable
database. Re-enable it when the new API is ready, before rerunning Playwright. This matches the initial deployment,
where the fixture is absent at startup. Otherwise the startup reconciler can exceed the probe budget while
checking 5,000 workspaces with no jobs. A fresh lab seeded after startup for each build also works.

The sample administrator and AWS member use separate sessions. The first pass saves screenshots and checks every
offset against the expected IDs. Five timed passes measure navigation, next-page clicks and searches through
rendered results, including debounce. Browser counts include fetch/XHR calls during each action. GraphQL counts
are a subset. The API regression test in ProjectSummaryTests measures SQL separately.

Copy the printed evidence directory outside Git before cleanup. Compare medians per role and action. Investigate
loads over 2 seconds, interactions over 1 second and slowdowns over both 20% and 200 ms. Repeat flagged cases.
Keep only sanitized screenshots and aggregate results for the PR. Use the helper's cleanup command with
`TK_PROFILE=tk-4041` and the matching profile argument.

## Outbound pull executor

Use a disposable, Calico-enabled `tk-pull-3526` lab with the branch builds and its
private kubeconfig. Deploy the central chart with two API replicas, one push
executor, zero-secret execution and `api.pullEnabled=true`. Use the seeded simple
organization and the local administrator. Install the chart's pull-executor example
as release `remote` in a fresh `terrakube-pull` namespace with three replicas,
the branch executor image, lab HTTPS API and registry domains, lab CA, and
registration Secret named `enrollment`. The test creates that Secret. The remote
release can be installed without waiting until the Secret exists.

Run only against a dedicated lab. The test replaces the enrollment Secret, sets
namespace network policy, restarts the Deployment and replaces one idle Pod.
Record the UID when creating the empty namespace. Never adopt an existing namespace.

```sh
state="$HOME/.local/state/terrakube-minikube/tk-pull-3526"
export KUBECONFIG="$state/kubeconfig"
test "$(kubectl config current-context)" = tk-pull-3526
kubectl create namespace terrakube-pull -o jsonpath='{.metadata.uid}' > "$state/pull-uid"
# Install the remote release with lab-specific values here.
cd e2e
npx playwright test -c minikube/playwright-3526.config.ts
```

The test requires Chrome, kubectl and Terraform 1.16.1. It creates a new Agent
through the UI and workspaces through the API. Terraform uses a built-in resource
and a bounded sleep on three test workspaces to make concurrent execution
observable. The lab directory contains credentials. Publish only inspected
screenshots. Revoke enrollment and metrics credentials and use the lab cleanup
command after collecting evidence.
