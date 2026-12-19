package io.terrakube.api.plugin.cost;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WorkspaceCostRollupControllerTest {

    @Test
    void returnsCostSummaryViaCostV1Endpoint() throws Exception {
        WorkspaceCostRollupService service = mock(WorkspaceCostRollupService.class);
        WorkspaceCostRollupController controller = new WorkspaceCostRollupController(service);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

        String orgId = UUID.randomUUID().toString();
        String projectId = UUID.randomUUID().toString();
        Authentication auth = mock(Authentication.class);

        WorkspaceCostRollupResponse payload = new WorkspaceCostRollupResponse(
                orgId,
                projectId,
                3,
                2,
                true,
                List.of(new WorkspaceCostRollupResponse.CurrencyTotal("USD", new BigDecimal("410.50"), 2)),
                List.of(new WorkspaceCostRollupResponse.ProjectTotal(
                        projectId,
                        "Production",
                        2,
                        List.of(new WorkspaceCostRollupResponse.CurrencyTotal("USD", new BigDecimal("410.50"), 2))
                ))
        );
        when(service.getCostSummary(orgId, projectId, auth)).thenReturn(payload);

        mockMvc.perform(get("/cost/v1/organization/{orgId}/cost-summary", orgId)
                        .param("projectId", projectId)
                        .principal(auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.organizationId").value(orgId))
                .andExpect(jsonPath("$.projectId").value(projectId))
                .andExpect(jsonPath("$.totalWorkspaces").value(3))
                .andExpect(jsonPath("$.pricedWorkspaces").value(2))
                .andExpect(jsonPath("$.estimated").value(true))
                .andExpect(jsonPath("$.currencyTotals[0].currency").value("USD"))
                .andExpect(jsonPath("$.currencyTotals[0].totalMonthlyCost").value(410.50))
                .andExpect(jsonPath("$.projectTotals[0].projectName").value("Production"));

        verify(service).getCostSummary(orgId, projectId, auth);
    }
}
