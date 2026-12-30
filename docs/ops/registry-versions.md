# Choosing a registry version

Press `/` to search by name or paste a source address, including the port if
your registry uses one. Switch between **Compact** and **Cards** as you would
in Projects. The filters apply to each entry’s default version. To find a
prerelease of a module that also has a stable version, open the module and
use its version list.

![Search and filter modules in the compact registry view](../images/registry/registry-modules.png)

Open a module or provider and select a version. The usage
example prefers a stable release when one is available. A later prerelease
stays in the list so you can test it without changing the version other users
copy by default.

![Provider versions with a stable release selected](../images/registry/provider-versions.png)

Check that your provider has a package for the operating system and architecture
where Terraform or OpenTofu will run. An imported version with no packages has
no install example yet. Choose an available release or wait for the next refresh.
For a hosted provider, the signature must be verified and at least one package
published before the version can be installed.

## Try a prerelease

1. Select the prerelease in the version list.
2. Choose **Copy configuration**. Keep the exact version, including the suffix
   after the hyphen. If Terrakube uses a custom port, keep it in the source address.
3. Run `terraform init` or `tofu init` in a test workspace, then review the plan.
   For a provider, check the changes to `.terraform.lock.hcl` as well.

<img src="../images/registry/module-pin.png" width="320" alt="An exact module prerelease pin on a registry running on port 8443">
