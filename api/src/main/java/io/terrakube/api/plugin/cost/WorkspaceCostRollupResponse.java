package io.terrakube.api.plugin.cost;

import java.math.BigDecimal;
import java.util.List;

public record WorkspaceCostRollupResponse(
        String organizationId,
        String projectId,
        int totalWorkspaces,
        int pricedWorkspaces,
        boolean estimated,
        List<CurrencyTotal> currencyTotals,
        List<ProjectTotal> projectTotals) {

    public record CurrencyTotal(
            String currency,
            BigDecimal totalMonthlyCost,
            int pricedCount) {
    }

    public record ProjectTotal(
            String projectId,
            String projectName,
            int pricedCount,
            List<CurrencyTotal> currencyTotals) {
    }
}
