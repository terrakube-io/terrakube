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

## Expected browser results

The [project list](4034/01-projects.png) starts with two workspaces per project.
[Variables fail safely](4034/02-variables-retry.png) and [recover on retry](4034/03-variables.png).
The [blocked dialog](4034/04-delete-retry.png) requires [fresh confirmation](4034/05-delete-confirm.png) after retry.
The [two unassigned workspaces](4034/06-unassigned.png) survive deletion and the [control project](4034/07-control.png) retains its workspaces.
