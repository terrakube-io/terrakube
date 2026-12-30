# Resource-specific policy exemptions

In **Run Details → Policy checks**, choose **Add exemption** on the failed resource. Check the prefilled **Resource address** before saving. For example, exempting `terraform_data.sample[0]` leaves `terraform_data.sample[1]` subject to the same rule. Run the plan again to verify the exempted address and any remaining violations.

**Clearing the address waives the rule for all resources in the selected scope.** The edit form asks for confirmation before saving this change. Review the justification when widening a waiver. A project or organization waiver applies to every eligible workspace, including resources at the same address in different workspaces. Check for overlapping broad exemptions before relying on a narrower one. Existing exemptions remain broad even if their justification names a resource.

## Policy and API contract

Have the Rego rule return the complete Terraform address in `resource` or `address` on each violation. Use the address from the resource change, including module paths and instance keys. A text-only violation has no resource address and can only match an all-resources exemption.

The JSON:API `policy_exemption` attribute `resourceAddress` accepts up to 512 characters. The API and executor trim surrounding whitespace before exact, case-sensitive matching. Wildcards have no special meaning. Omitting the attribute on PATCH preserves it. Send explicit null to clear it. On creation, omit the attribute or send null for all resources. Empty strings, whitespace-only strings and control characters are rejected. The structured result keeps the observed `address` and records the matched restriction in `exemptedViolations[].resourceAddress`.

When both a resource waiver and a broader waiver match, run details and PR comments use the specific waiver’s ticket. The MCP tools `list_policy_exemptions` and `get_policy_exemption` return the nullable `resourceAddress`.

## Deployment and rollback

Upgrade long-running executors and ephemeral executor images first, then all API replicas and the UI. **Wait until every API replica is upgraded before creating restricted exemptions.** This is an operational requirement. The API does not enforce a rollout gate. Older APIs can read a restricted database row as a rule-wide exemption. New APIs send restricted exemptions separately so older executors cannot accidentally apply them to the entire rule.

Before downgrading the API, pause affected jobs, drain pending dispatches, export and revoke restricted exemptions, and verify that no restricted rows remain. Keep the nullable database column. Clearing the addresses would turn the exemptions into broad waivers.
