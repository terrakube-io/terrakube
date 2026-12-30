# Resource-specific policy exemptions

In **Run Details → Policy checks**, choose **Add exemption** on the failed resource. Check the prefilled **Resource address** before saving. For example, exempting `terraform_data.sample[0]` leaves `terraform_data.sample[1]` subject to the same rule. Run the plan again to verify the exempted address and any remaining violations.

**Clearing the address waives the rule for all resources in the selected scope.** The edit form asks for confirmation before saving this change. Review the justification when widening a waiver. A project or organization waiver applies to every eligible workspace, including resources at the same address in different workspaces. Check for overlapping broad exemptions before relying on a narrower one. Existing exemptions remain broad even if their justification names a resource.

## Policy and API contract

Have the Rego rule return the complete Terraform address in `resource` or `address` on each violation. Use the address from the resource change, including module paths and instance keys. A text-only violation has no resource address and can only match an all-resources exemption.

The JSON:API `policy_exemption` attribute `resourceAddress` accepts up to 512 characters. The API and executor trim surrounding whitespace before exact, case-sensitive matching. Wildcards have no special meaning. Omitting the attribute on PATCH preserves it. Send explicit null to clear it. On creation, omit the attribute or send null for all resources. Empty strings, whitespace-only strings and control characters are rejected. The structured result keeps the observed `address` and records the matched restriction in `exemptedViolations[].resourceAddress`.

When both a resource waiver and a broader waiver match, run details and PR comments use the specific waiver’s ticket. The MCP tools `list_policy_exemptions` and `get_policy_exemption` return the nullable `resourceAddress`.

## Review existing exemptions before upgrading from 2.34.4

**Review project and organization exemptions before the first API replica is upgraded.** The 2.34.4 resolver could skip both scopes. An existing exemption can start applying again as soon as an upgraded API replica dispatches a run. An old exemption covers all resources matched by the rule, even if its justification names a single resource.

1. In each organization, open **Settings → Policy sets → Exemptions**. Clear the search, select **All policy sets** and **All statuses**, and review **Organization-wide** and **Project** separately. Include permanent and soon-to-expire entries.
2. Pause exemption edits while taking inventory. With an authorized account, request `GET /api/v1/organization/{organizationId}/policyExemption?include=policySet,workspace,project&sort=id`. Record each exemption ID, policy set, `ruleId`, ticket, justification, scope and `expiresAt`. Check entries with no expiry or a future expiry.
3. **The 2.34.4 UI and API can stop at 500 entries.** After each nonempty page, repeat the same GET with the query parameter `filter[policy_exemption]` set to `id=gt={lastId}`. Replace `{lastId}` with the last exemption ID on that page. Keep `sort=id` and update the filter until `data` is empty, even if one rule has more than 500 exemptions. Reconcile by ID. Pause the upgrade if a read fails, IDs repeat, the inventory changes or you cannot account for every scope and entry.
4. Ask policy owners to confirm which exemptions should still apply across those workspaces. Use **Revoke exemption** for entries that are no longer approved. If a narrower replacement is needed, wait until all API replicas and executors are upgraded before creating it. Rerun a representative plan and check the exemption tickets and remaining violations under **Policy checks**.

## Deployment and rollback

Upgrade long-running executors and ephemeral executor images first, then all API replicas and the UI. **Wait until every API replica is upgraded before creating restricted exemptions.** This is an operational requirement. The API does not enforce a rollout gate. Older APIs can read a restricted database row as a rule-wide exemption. New APIs send restricted exemptions separately so older executors cannot accidentally apply them to the entire rule.

Before downgrading the API, pause affected jobs, drain pending dispatches, export and revoke restricted exemptions, and verify that no restricted rows remain. Keep the nullable database column. Clearing the addresses would turn the exemptions into broad waivers.
