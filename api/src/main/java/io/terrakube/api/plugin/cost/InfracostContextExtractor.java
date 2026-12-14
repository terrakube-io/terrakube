package io.terrakube.api.plugin.cost;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.rs.job.step.Step;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.net.URI;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class InfracostContextExtractor {

    private static final String CONTEXT_KEY_PREFIX = "infracost";
    private static final String STEP_KEY_PREFIX = CONTEXT_KEY_PREFIX + "/";
    private static final String STEP_CONTAINER_KEY = "infracostSteps";
    private static final String STEP_CONTAINER_PREFIX = STEP_CONTAINER_KEY + "/";
    private static final Pattern CURRENCY_PATTERN = Pattern.compile("^[A-Z]{3,10}$");
    private static final String DEFAULT_CURRENCY = "USD";

    private final StorageTypeService storageTypeService;
    private final ObjectMapper objectMapper;

    public Optional<InfracostSummary> extract(int jobId) {
        return extract(jobId, List.of());
    }

    public Optional<InfracostSummary> extract(int jobId, List<Step> steps) {
        if (storageTypeService == null) {
            return Optional.empty();
        }
        try {
            String contextJson = storageTypeService.getContext(jobId);
            return extractFromContextJson(contextJson, steps);
        } catch (Exception e) {
            log.debug("Unable to read Infracost context for job {}: {}", jobId, e.getMessage());
            return Optional.empty();
        }
    }

    public Optional<InfracostSummary> extractFromContextJson(String contextJson) {
        return extractFromContextJson(contextJson, List.of());
    }

    public Optional<InfracostSummary> extractFromContextJson(String contextJson, List<Step> steps) {
        if (contextJson == null || contextJson.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = objectMapper.readTree(contextJson);
            return extractFromRootNode(root, steps);
        } catch (Exception e) {
            log.debug("Failed to parse Infracost context JSON: {}", e.getMessage());
            return Optional.empty();
        }
    }

    public Optional<InfracostSummary> extractFromRootNode(JsonNode root, List<Step> steps) {
        JsonNode infracost = resolveInfracostNode(root, steps);
        if (infracost == null || !infracost.isObject()) {
            return Optional.empty();
        }

        String status = textOrNull(infracost.get("status"));
        if (status == null) {
            status = infracost.has("errorMessage") ? "ERROR" : "SUCCESS";
        }

        String currency = sanitizeCurrency(textOrNull(infracost.get("currency")));

        JsonNode summaryNode = infracost.path("summary");
        return Optional.of(new InfracostSummary(
                status,
                currency,
                decimalOrNull(infracost.get("totalMonthlyCost")),
                decimalOrNull(infracost.get("pastTotalMonthlyCost")),
                decimalOrNull(infracost.get("diffTotalMonthlyCost")),
                summaryNode.path("totalDetectedResources").asInt(0),
                summaryNode.path("totalSupportedResources").asInt(0),
                summaryNode.path("totalUnsupportedResources").asInt(0),
                summaryNode.path("totalNoPriceResources").asInt(0),
                sanitizeShareUrl(textOrNull(infracost.get("shareUrl"))),
                textOrNull(infracost.get("errorMessage"))
        ));
    }

    private static JsonNode resolveInfracostNode(JsonNode root, List<Step> steps) {
        if (root == null || !root.isObject()) {
            return null;
        }
        JsonNode stepContainer = root.get(STEP_CONTAINER_KEY);
        JsonNode infracostContainer = root.get(CONTEXT_KEY_PREFIX);
        if (steps != null && !steps.isEmpty()) {
            List<Step> descendingSteps = steps.stream()
                    .filter(s -> s != null && s.getId() != null)
                    .sorted(Comparator.comparingInt(Step::getStepNumber).reversed())
                    .toList();
            for (Step step : descendingSteps) {
                String stepId = step.getId().toString();
                if (stepContainer != null && stepContainer.isObject()) {
                    JsonNode node = stepContainer.get(stepId);
                    if (node != null && node.isObject()) {
                        return node;
                    }
                }
                JsonNode flatStepNode = root.get(STEP_CONTAINER_PREFIX + stepId);
                if (flatStepNode != null && flatStepNode.isObject()) {
                    return flatStepNode;
                }
            }
            for (Step step : descendingSteps) {
                String stepId = step.getId().toString();
                // Legacy step-scoped payloads stored under infracost/<stepId>.
                if (infracostContainer != null && infracostContainer.isObject()) {
                    JsonNode nestedStepNode = infracostContainer.get(stepId);
                    if (nestedStepNode != null && nestedStepNode.isObject()) {
                        return nestedStepNode;
                    }
                }
                JsonNode flatLegacyNode = root.get(STEP_KEY_PREFIX + stepId);
                if (flatLegacyNode != null && flatLegacyNode.isObject()) {
                    return flatLegacyNode;
                }
            }
        }

        // Deterministic fallback without matching steps: prefer executor-owned infracostSteps over legacy infracost.
        JsonNode bestExecutorStep = selectDeterministicStepEntry(stepContainer, root, STEP_CONTAINER_PREFIX);
        if (bestExecutorStep != null) {
            return bestExecutorStep;
        }
        if (stepContainer != null && stepContainer.isObject() && looksLikeInfracostPayload(stepContainer)) {
            return stepContainer;
        }

        JsonNode bestLegacyStep = selectDeterministicPrefixed(root, STEP_KEY_PREFIX);
        if (bestLegacyStep != null) {
            return bestLegacyStep;
        }

        if (infracostContainer != null && infracostContainer.isObject()) {
            if (!looksLikeInfracostPayload(infracostContainer)) {
                JsonNode nestedMatched = selectDeterministicChild(infracostContainer);
                if (nestedMatched != null) {
                    return nestedMatched;
                }
            }
            return infracostContainer;
        }
        return null;
    }

    private static JsonNode selectDeterministicStepEntry(JsonNode container, JsonNode root, String prefix) {
        StepCandidate best = null;
        if (container != null && container.isObject()) {
            best = pickBetter(best, selectDeterministicChildCandidate(container));
        }
        best = pickBetter(best, selectDeterministicPrefixedCandidate(root, prefix));
        return best != null ? best.node() : null;
    }

    private static JsonNode selectDeterministicPrefixed(JsonNode root, String prefix) {
        StepCandidate best = selectDeterministicPrefixedCandidate(root, prefix);
        return best != null ? best.node() : null;
    }

    private static JsonNode selectDeterministicChild(JsonNode container) {
        StepCandidate best = selectDeterministicChildCandidate(container);
        return best != null ? best.node() : null;
    }

    private static StepCandidate selectDeterministicPrefixedCandidate(JsonNode root, String prefix) {
        StepCandidate best = null;
        Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (entry.getKey().startsWith(prefix) && entry.getValue() != null && entry.getValue().isObject()) {
                String id = entry.getKey().substring(prefix.length());
                best = pickBetter(best, new StepCandidate(id, entry.getValue()));
            }
        }
        return best;
    }

    private static StepCandidate selectDeterministicChildCandidate(JsonNode container) {
        if (container == null || !container.isObject()) {
            return null;
        }
        StepCandidate best = null;
        Iterator<Map.Entry<String, JsonNode>> fields = container.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (entry.getValue() != null && entry.getValue().isObject() && looksLikeInfracostPayload(entry.getValue())) {
                best = pickBetter(best, new StepCandidate(entry.getKey(), entry.getValue()));
            }
        }
        return best;
    }

    private record StepCandidate(String key, JsonNode node) {
    }

    private static StepCandidate pickBetter(StepCandidate current, StepCandidate challenger) {
        if (challenger == null) {
            return current;
        }
        if (current == null) {
            return challenger;
        }
        String currentTime = textOrNull(current.node().get("timeGenerated"));
        String challengerTime = textOrNull(challenger.node().get("timeGenerated"));
        if (currentTime != null && challengerTime != null) {
            int timeCmp = compareTimestamps(challengerTime, currentTime);
            if (timeCmp != 0) {
                return timeCmp > 0 ? challenger : current;
            }
        } else if (challengerTime != null) {
            return challenger;
        } else if (currentTime != null) {
            return current;
        }
        return challenger.key().compareTo(current.key()) > 0 ? challenger : current;
    }

    private static int compareTimestamps(String a, String b) {
        try {
            return java.time.Instant.parse(a).compareTo(java.time.Instant.parse(b));
        } catch (RuntimeException _) {
            return a.compareTo(b);
        }
    }

    private static boolean looksLikeInfracostPayload(JsonNode node) {
        return node.has("status")
                || node.has("totalMonthlyCost")
                || node.has("pastTotalMonthlyCost")
                || node.has("diffTotalMonthlyCost")
                || node.has("errorMessage")
                || node.has("projects")
                || node.has("version");
    }

    public static String sanitizeCurrency(String raw) {
        if (raw == null) {
            return DEFAULT_CURRENCY;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        return CURRENCY_PATTERN.matcher(normalized).matches() ? normalized : DEFAULT_CURRENCY;
    }

    static String sanitizeShareUrl(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || containsUnsafeMarkdownOrWhitespace(trimmed)) {
            return null;
        }
        try {
            URI uri = URI.create(trimmed);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null) {
                return null;
            }
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return null;
            }
            String normalizedHost = host.toLowerCase(Locale.ROOT);
            if ("infracost.io".equals(normalizedHost) || normalizedHost.endsWith(".infracost.io")) {
                return trimmed;
            }
            return null;
        } catch (IllegalArgumentException _) {
            return null;
        }
    }

    private static boolean containsUnsafeMarkdownOrWhitespace(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isWhitespace(ch) || ch == '(' || ch == ')' || ch == '[' || ch == ']'
                    || ch == '<' || ch == '>' || ch == '"' || ch == '\'') {
                return true;
            }
        }
        return false;
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        String text = node.asText();
        return text == null || text.isBlank() ? null : text.trim();
    }

    private static BigDecimal decimalOrNull(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.decimalValue();
        }
        if (node.isTextual()) {
            String raw = node.asText().trim();
            if (raw.isEmpty()) {
                return null;
            }
            try {
                return new BigDecimal(raw);
            } catch (NumberFormatException _) {
                return null;
            }
        }
        return null;
    }
}
