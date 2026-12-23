package io.terrakube.api.plugin.notification.payload;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.terrakube.api.plugin.cost.InfracostSummary;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.notification.NotificationChannelType;
import io.terrakube.api.rs.notification.NotificationMessageStyle;

@Component
public class TeamsPayloadBuilder implements NotificationPayloadBuilder {
    private static final String TITLE = "title";
    private static final String VALUE = "value";

    private final ObjectMapper objectMapper;

    public TeamsPayloadBuilder(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public NotificationChannelType supports() {
        return NotificationChannelType.TEAMS;
    }

    @Override
    public String build(NotificationContext context) {
        if (context.messageStyle() == NotificationMessageStyle.SIMPLE) {
            return buildCompactPayload(context);
        }

        boolean isDrift = context.driftSummary() != null;
        List<Map<String, Object>> body = new ArrayList<>();
        if (context.workspaceUrl() != null && !context.workspaceUrl().isBlank()) {
            body.add(Map.of("type", "TextBlock", "isSubtle", true, "text", "Run notification for ["
                    + context.organizationName() + "/" + context.workspaceName() + "](" + context.workspaceUrl() + ")"));
        }
        body.add(Map.of("type", "TextBlock", "size", "Large", "weight", "Bolder",
                "text", context.workspaceName() + " - " + (isDrift ? "Drift Detected" : context.jobStatus().name())));
        body.add(Map.of("type", "FactSet", "facts", buildFacts(context)));
        if (!isDrift && context.jobStatus() == JobStatus.failed && context.failureReason() != null
                && !context.failureReason().isBlank()) {
            body.add(Map.of("type", "TextBlock", "wrap", true,
                    "text", "Failure reason: " + context.failureReason()));
        }

        Map<String, Object> card = new java.util.LinkedHashMap<>();
        card.put("$schema", "http://adaptivecards.io/schemas/adaptive-card.json");
        card.put("type", "AdaptiveCard");
        card.put("version", "1.4");
        card.put("body", body);
        if (context.runUrl() != null && !context.runUrl().isBlank()) {
            card.put("actions", List.of(Map.of(
                    "type", "Action.OpenUrl",
                    TITLE, isDrift ? "View Drift Plan" : "View Run",
                    "url", context.runUrl())));
        }

        Map<String, Object> attachment = Map.of(
                "contentType", "application/vnd.microsoft.card.adaptive",
                "content", card);

        try {
            return objectMapper.writeValueAsString(Map.of("type", "message", "attachments", List.of(attachment)));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to render Teams payload", e);
        }
    }

    private static List<Map<String, Object>> buildFacts(NotificationContext context) {
        List<Map<String, Object>> facts = new ArrayList<>();
        facts.add(Map.of(TITLE, "Organization", VALUE, context.organizationName()));
        facts.add(Map.of(TITLE, "Job", VALUE, "#" + context.jobId()));
        if (context.driftSummary() != null) {
            facts.add(Map.of(TITLE, "Event", VALUE, "Drift Detected"));
            facts.add(Map.of(TITLE, "Drifted Resources", VALUE, context.driftSummary().formattedCounts()));
            if (context.driftSummary().firstSeen() != null) {
                facts.add(Map.of(TITLE, "First Seen", VALUE, context.driftSummary().firstSeen().toInstant().toString()));
            }
        }
        if (context.commitId() != null && !context.commitId().isBlank()) {
            facts.add(Map.of(TITLE, "Commit", VALUE, context.commitId()));
        }
        if (context.configurationName() != null && !context.configurationName().isBlank()) {
            facts.add(Map.of(TITLE, "Notification", VALUE, context.configurationName()));
        }
        appendCostFacts(facts, context.costSummary());
        return facts;
    }

    @Override
    public String enrichCost(String payload, InfracostSummary costSummary) {
        List<Map<String, Object>> costFacts = buildCostFacts(costSummary);
        if (costFacts.isEmpty() || payload == null || payload.isBlank()) {
            return payload;
        }
        try {
            JsonNode tree = objectMapper.readTree(payload);
            if (!(tree instanceof ObjectNode root)) {
                return payload;
            }
            JsonNode attachments = root.get("attachments");
            if (!(attachments instanceof ArrayNode attArray) || attArray.isEmpty()) {
                return payload;
            }
            JsonNode bodyNode = attArray.get(0).path("content").get("body");
            if (!(bodyNode instanceof ArrayNode bodyArray)) {
                return payload;
            }
            for (JsonNode item : bodyArray) {
                if ("FactSet".equals(item.path("type").asText(""))
                        && item.get("facts") instanceof ArrayNode factsArray) {
                    for (JsonNode fact : factsArray) {
                        if ("Est. Monthly Cost".equals(fact.path(TITLE).asText(""))) {
                            return payload;
                        }
                    }
                    for (Map<String, Object> costFact : costFacts) {
                        factsArray.add(objectMapper.valueToTree(costFact));
                    }
                    return objectMapper.writeValueAsString(root);
                }
            }
            return payload;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to enrich Teams payload with cost estimation", e);
        }
    }

    private static void appendCostFacts(List<Map<String, Object>> facts, InfracostSummary cost) {
        facts.addAll(buildCostFacts(cost));
    }

    private static List<Map<String, Object>> buildCostFacts(InfracostSummary cost) {
        if (cost == null || !cost.isSuccess() || cost.totalMonthlyCost() == null) {
            return List.of();
        }
        List<Map<String, Object>> facts = new ArrayList<>();
        facts.add(Map.of(TITLE, "Est. Monthly Cost", VALUE, cost.formatTotalMonthlyCost()));
        facts.add(Map.of(TITLE, "Est. Monthly Delta", VALUE, cost.formatMonthlyDelta()));
        if (cost.unpricedResourceCount() > 0) {
            facts.add(Map.of(TITLE, "Unpriced Resources",
                    VALUE, String.valueOf(cost.unpricedResourceCount())));
        }
        return facts;
    }

    // SIMPLE-style configurations get a single-line card instead of the full one - no facts, no
    // failure reason, no View Run button. Unlike Slack, Teams' incoming-webhook envelope has no
    // documented plain-text-only message form, so this still has to be a valid (if minimal)
    // Adaptive Card rather than a bare "text" field.
    private String buildCompactPayload(NotificationContext context) {
        String text;
        if (context.driftSummary() != null) {
            text = context.workspaceName() + " - Drift Detected (" + context.driftSummary().formattedCounts() + ")";
            if (context.runUrl() != null && !context.runUrl().isBlank()) {
                text += " - [View Drift Plan](" + context.runUrl() + ")";
            }
        } else {
            text = context.workspaceName() + " - " + context.jobStatus().name();
        }
        Map<String, Object> body = Map.of("type", "TextBlock", "wrap", true,
                "text", text);

        Map<String, Object> card = Map.of(
                "$schema", "http://adaptivecards.io/schemas/adaptive-card.json",
                "type", "AdaptiveCard",
                "version", "1.4",
                "body", List.of(body));

        Map<String, Object> attachment = Map.of(
                "contentType", "application/vnd.microsoft.card.adaptive",
                "content", card);

        try {
            return objectMapper.writeValueAsString(Map.of("type", "message", "attachments", List.of(attachment)));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to render Teams payload", e);
        }
    }
}
