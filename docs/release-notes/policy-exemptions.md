# Resource-specific policy exemptions

Run Details now prefills the Terraform resource address when you create a policy exemption from a violation. Existing exemptions still cover all resources in their scope. Follow the [upgrade and rollback procedure](../ops/policy-exemptions.md#deployment-and-rollback) before using this feature in a mixed-version deployment.

Automation reading `policy-evaluations/<jobId>/violations.json` should accept a null or absent `address` when OPA supplies no address. Earlier executors used the placeholders `global` and `resource`. For exempted violations, `address` identifies the affected resource and `resourceAddress` identifies the waiver restriction. A null or absent restriction means all resources in scope.

## Example with two instances

The same rule failed for both instances. After adding a waiver for `terraform_data.sample[0]`, the next run still blocks on `terraform_data.sample[1]`.

![Run Details showing one exempted instance and one hard-mandatory violation](../images/policy-exemptions/after.png)

<details>
<summary>Creating a waiver from Run Details</summary>

The selected violation supplies the resource address. Check the address before saving.

![Create exemption with the exact Terraform address filled in](../images/policy-exemptions/create.png)

</details>

Clearing a saved address requires confirmation because the waiver would cover all current and future resources in scope.

![Confirmation when removing an address restriction](../images/policy-exemptions/confirm.png)
