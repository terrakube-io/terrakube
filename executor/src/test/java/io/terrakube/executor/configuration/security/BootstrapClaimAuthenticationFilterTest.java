package io.terrakube.executor.configuration.security;

import io.terrakube.executor.service.executor.ExecutorCapacityGate;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.mode.bootstrap.ExecutorClaimClient;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BootstrapClaimAuthenticationFilterTest {

    private static final String VALID_TOKEN = "tkb_abcdefghijklmnopqrstuvwxyz0123456789ABCDEF";

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void validBootstrapTokenClaimsJobSetsAuthorityAndAttachesJob() throws Exception {
        ExecutorClaimClient claimClient = mock(ExecutorClaimClient.class);
        ExecutorCapacityGate gate = new ExecutorCapacityGate();
        BootstrapClaimAuthenticationFilter filter = new BootstrapClaimAuthenticationFilter(claimClient, gate);

        TerraformJob job = new TerraformJob();
        job.setJobId("42");
        when(claimClient.claim(VALID_TOKEN)).thenReturn(job);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/terraform-rs");
        request.setServletPath("/api/v1/terraform-rs");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        verify(chain).doFilter(request, response);
        assertThat(request.getAttribute(BootstrapClaimAuthenticationFilter.CLAIMED_JOB_ATTR)).isSameAs(job);
        assertThat(SecurityContextHolder.getContext().getAuthentication().getAuthorities())
                .anyMatch(a -> ExecutorManagerResolver.ROLE_API_DISPATCHER.equals(a.getAuthority()));
    }

    @Test
    void busyPodReturns503WithoutConsumingBootstrapToken() throws Exception {
        ExecutorClaimClient claimClient = mock(ExecutorClaimClient.class);
        ExecutorCapacityGate gate = new ExecutorCapacityGate();
        assertThat(gate.tryAcquire()).isTrue();
        BootstrapClaimAuthenticationFilter filter = new BootstrapClaimAuthenticationFilter(claimClient, gate);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/terraform-rs");
        request.setServletPath("/api/v1/terraform-rs");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        assertThat(response.getContentAsString()).isEqualTo("Executor is busy");
        assertThat(response.getErrorMessage()).isNull();
        verifyNoInteractions(claimClient);
        verifyNoInteractions(chain);
    }

    @Test
    void malformedOrUnauthorizedTokenReturns401() throws Exception {
        ExecutorClaimClient claimClient = mock(ExecutorClaimClient.class);
        ExecutorCapacityGate gate = new ExecutorCapacityGate();
        BootstrapClaimAuthenticationFilter filter = new BootstrapClaimAuthenticationFilter(claimClient, gate);

        MockHttpServletRequest badRequest = new MockHttpServletRequest("POST", "/api/v1/terraform-rs");
        badRequest.setServletPath("/api/v1/terraform-rs");
        badRequest.addHeader(HttpHeaders.AUTHORIZATION, "Bearer not-a-tkb-token");
        MockHttpServletResponse badResponse = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(badRequest, badResponse, chain);
        assertThat(badResponse.getStatus()).isEqualTo(HttpServletResponse.SC_UNAUTHORIZED);
        assertThat(badResponse.getContentAsString()).isEqualTo("Invalid bootstrap token format");
        assertThat(badResponse.getErrorMessage()).isNull();
        verifyNoInteractions(claimClient);

        when(claimClient.claim(VALID_TOKEN)).thenThrow(
                new ExecutorClaimClient.BootstrapClaimUnauthorizedException("replayed", null));
        MockHttpServletRequest replayRequest = new MockHttpServletRequest("POST", "/api/v1/terraform-rs");
        replayRequest.setServletPath("/api/v1/terraform-rs");
        replayRequest.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + VALID_TOKEN);
        MockHttpServletResponse replayResponse = new MockHttpServletResponse();

        filter.doFilter(replayRequest, replayResponse, chain);
        assertThat(replayResponse.getStatus()).isEqualTo(HttpServletResponse.SC_UNAUTHORIZED);
        verifyNoInteractions(chain);
    }
}
