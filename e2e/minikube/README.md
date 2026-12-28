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
