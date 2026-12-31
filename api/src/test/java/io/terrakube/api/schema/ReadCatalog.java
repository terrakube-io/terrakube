package io.terrakube.api.schema;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Paths use Elide relationship aliases. A path segment before another collection needs an id. */
final class ReadCatalog {
    record ReadResource(String type, String path, List<String> fields, List<String> filters) {
        ReadResource filter(String... names) {
            return new ReadResource(type, path, fields, List.of(names));
        }
    }

    private static ReadResource read(String type, String path, String fields) {
        return new ReadResource(type, path, Arrays.asList(fields.split(" ")), List.of());
    }

    static final Map<String, String> EXCLUDED = Map.of(
        "github_app_token", "Credential issuance",
        "module_share", "Restricted cross-organization grant metadata");

    static List<ReadResource> resources() {
        return List.of(
            read("organization", "organization", "name description disabled").filter("name"),
            read("workspace", "organization/workspace", "name description terraformVersion lastJobStatus locked driftStatus executionMode").filter("name", "lastJobStatus", "locked"),
            read("job", "workspace/job", "status commitId templateReference planAdd planChange planDestroy").filter("status"),
            read("step", "organization/job/step", "name status stepNumber executionPhase").filter("status"),
            read("address", "organization/job/address", "name"),
            read("history", "workspace/history", "serial jobReference"),
            read("runTrigger", "workspace/runTriggers", "enabled"),
            read("schedule", "workspace/schedule", "enabled cron"),
            read("workspacetag", "workspace/workspaceTag", "tagId"),
            read("agent", "organization/agent", "name"),
            read("project", "organization/project", "name description").filter("name"),
            read("project_summary", "organization/projectSummary", "name workspaceCount failedCount driftedCount"),
            read("project_tag", "project/projectTag", "tagId"),
            read("tag", "organization/tag", "name"),
            read("team", "organization/team", "name role"),
            read("project_access", "project/projectAccess", "name role"),
            read("access", "workspace/access", "name role"),
            read("template", "organization/template", "name version"),
            read("action", "action", "name category active"),
            read("announcement", "organization/announcement", "title active severity"),
            // Credential and variable resources expose metadata only.
            read("variable", "workspace/variable", "key category sensitive hcl"),
            read("globalvar", "organization/globalvar", "key category sensitive hcl"),
            read("collection", "organization/collection", "name priority"),
            read("item", "organization/collection/item", "key category sensitive hcl"),
            read("reference", "workspace/reference", "scope"),
            read("ssh", "organization/ssh", "name sshType"),
            read("vcs", "organization/vcs", "name vcsType status"),
            read("federated", "federated", "name"),
            read("federated_claim", "federated/claims", "claimKey"),
            read("notification_configuration", "organization/notificationConfiguration", "name active channelType"),
            read("notification_trigger", "notification_configuration/triggers", "eventType jobStatus"),
            read("webhook", "webhook", "migratedV2"),
            read("webhook_event", "webhook/events", "event priority"),
            read("policy_set", "organization/policySet", "name enforcementLevel global"),
            read("policy_set_parameter", "policy_set/parameters", "key"),
            read("policy_attachment", "policy_set/attachments", "createdDate"),
            read("policy_evaluation", "organization/job/policyEvaluation", "status passedRules hardMandatoryViolations"),
            read("policy_override", "organization/job/policyEvaluation/override", "overriddenAt"),
            read("provider_documentation", "organization/provider/version/documentation", "pageCount totalBytes"),
            read("provider_documentation_page", "organization/provider/version/documentation/page", "title kind slug"),
            read("policy_exemption", "organization/policyExemption", "ruleId resourceAddress expiresAt"),
            read("module", "organization/module", "name provider latestVersion").filter("name"),
            read("module_version", "organization/module/version", "version status"),
            read("provider", "organization/provider", "name registryNamespace").filter("name"),
            read("version", "organization/provider/version", "versionNumber status verified"),
            read("implementation", "organization/provider/version/implementation", "os arch filename"),
            read("provider_publish_event", "organization/providerPublishEvent", "action providerName versionNumber"),
            read("provider_signing_key", "organization/providerSigningKey", "keyId algorithm fingerprint")
        );
    }
}
