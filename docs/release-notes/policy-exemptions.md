# Resource-specific policy exemptions

Run Details now prefills the Terraform resource address when you create a policy exemption from a violation. Existing exemptions still cover all resources in their scope. Follow the [upgrade and rollback procedure](../ops/policy-exemptions.md#deployment-and-rollback) before using this feature in a mixed-version deployment.

Automation reading `policy-evaluations/<jobId>/violations.json` should accept a null or absent `address` when OPA supplies no address. Earlier executors used the placeholders `global` and `resource`. For exempted violations, `address` identifies the affected resource and `resourceAddress` identifies the waiver restriction. A null or absent restriction means all resources in scope.
