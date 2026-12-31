package io.terrakube.api.plugin.security.authentication.dex;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.routing.PublicUrls;
import io.terrakube.api.plugin.security.token.InternalTokenMintingService;
import io.terrakube.api.plugin.token.TokenProperties;
import io.terrakube.api.plugin.token.login.TerraformLoginProperties;
import io.terrakube.api.repository.FederatedRepository;
import io.terrakube.api.repository.PatRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.repository.TeamTokenRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.workspace.Workspace;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;

import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RemoteStateScopeTest {
    @Test
    void signedReaderOnlyGetsCurrentStateAndRequiredDiscoveryWhileStepIsActive() throws Exception {
        var org = new Organization();
        org.setId(UUID.randomUUID());
        var ws = new Workspace();
        ws.setId(UUID.randomUUID());
        var job = new Job();
        job.setId(42);
        job.setWorkspace(ws);
        job.setOrganization(org);
        job.setStatus(JobStatus.running);
        var step = new Step();
        step.setId(UUID.randomUUID());
        step.setJob(job);
        step.setStatus(JobStatus.running);
        var steps = mock(StepRepository.class);
        when(steps.findById(step.getId())).thenReturn(Optional.of(step));
        var properties = new TokenProperties();
        properties.setInternal(Base64.getUrlEncoder().encodeToString(new byte[64]));
        var token = new InternalTokenMintingService(properties.getInternal(), 5, 360)
                .scoped("remote-state-read", org.getId().toString(), ws.getId().toString(), "42",
                        step.getId().toString(), Instant.now().plusSeconds(300).getEpochSecond()).token();

        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(DexWebSecurityAdapter.class);
            context.addBeanFactoryPostProcessor(factory -> {
                factory.registerSingleton("steps", steps);
                factory.registerSingleton("tokens", properties);
                factory.registerSingleton("publicUrls", new PublicUrls("", "terrakube-api.localhost", "", ""));
                factory.registerSingleton("login", mock(TerraformLoginProperties.class));
                factory.registerSingleton("mapper", new ObjectMapper());
                factory.registerSingleton("pat", mock(PatRepository.class));
                factory.registerSingleton("teams", mock(TeamTokenRepository.class));
                factory.registerSingleton("federated", mock(FederatedRepository.class));
            });
            context.refresh();
            var filters = context.getBean("springSecurityFilterChain", Filter.class);
            String download = "/tfstate/v1/organization/org/workspace/ws-1/state/terraform.tfstate";
            for (String path : List.of("/remote/tfe/v2/ping",
                    "/remote/tfe/v2/organizations/org/entitlement-set",
                    "/remote/tfe/v2/organizations/org/workspaces/producer",
                    "/remote/tfe/v2/workspaces/ws-1/current-state-version", download)) {
                assertEquals(204, status(filters, token, "GET", path), path);
                assertEquals(403, status(filters, token, "PUT", path), path);
            }
            for (String path : List.of("/tfstate/v1/organization/org/workspace/ws-1/state/old.json",
                    "/tfstate/v1/organization/org/workspace/ws-1/backend/terraform.tfstate",
                    "/remote/tfe/v2/organizations/org/workspaces", "/api/v1/organization")) {
                assertEquals(403, status(filters, token, "GET", path), path);
            }
            verifyRejectionArchive(filters, steps, job, step, properties);
            step.setStatus(JobStatus.completed);
            assertEquals(401, status(filters, token, "GET", download));
        }
    }

    private void verifyRejectionArchive(Filter filters, StepRepository steps, Job job, Step step,
                                        TokenProperties properties) throws Exception {
        String version = UUID.randomUUID().toString();
        String path = "/remote/tfe/v2/configuration-versions/" + version + "/terraformContent.tar.gz";
        String attempt = UUID.randomUUID().toString();
        var minting = new InternalTokenMintingService(properties.getInternal(), 5, 360);
        String token = minting.rejectionArchive(job, step.getId().toString(),
                Instant.now().plusSeconds(300).getEpochSecond(), attempt, version).token();
        when(steps.countActivePullAttempt(org.mockito.ArgumentMatchers.eq(attempt),
                org.mockito.ArgumentMatchers.eq(step.getId().toString()), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(1L);
        assertEquals(401, status(filters, token, "GET", path));
        job.setStatus(JobStatus.rejected);
        assertEquals(204, status(filters, token, "GET", path));
        assertEquals(403, status(filters, token, "POST", path));
        assertEquals(403, status(filters, token, "GET", path.replace(version, UUID.randomUUID().toString())));
        assertEquals(403, status(filters, token, "GET", "/api/v1/organization"));
        assertEquals(403, status(filters, token, "GET", "/remote/tfe/v2/workspaces/ws-1/current-state-version"));
        step.setStatus(JobStatus.completed);
        assertEquals(401, status(filters, token, "GET", path));
        step.setStatus(JobStatus.running);
        when(steps.countActivePullAttempt(org.mockito.ArgumentMatchers.eq(attempt),
                org.mockito.ArgumentMatchers.eq(step.getId().toString()), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(0L);
        assertEquals(401, status(filters, token, "GET", path));
        verifyPushRejectionArchive(filters, job, step, minting, version, path);
    }

    private void verifyPushRejectionArchive(Filter filters, Job job, Step step, InternalTokenMintingService minting,
                                           String version, String path) throws Exception {
        String token = minting.rejectionArchive(job, step.getId().toString(),
                Instant.now().plusSeconds(300).getEpochSecond(), null, version).token();
        step.setStatus(JobStatus.rejected);
        assertEquals(204, status(filters, token, "GET", path));
        assertEquals(403, status(filters, token, "POST", path));
        assertEquals(403, status(filters, token, "GET", path.replace(version, UUID.randomUUID().toString())));
        assertEquals(403, status(filters, token, "GET", "/api/v1/organization"));
        step.setStatus(JobStatus.completed);
        assertEquals(401, status(filters, token, "GET", path));
        step.setStatus(JobStatus.rejected);
        job.setStatus(JobStatus.running);
        assertEquals(401, status(filters, token, "GET", path));
    }

    private int status(Filter filters, String token, String method, String path) throws Exception {
        var request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        request.addHeader("Authorization", "Bearer " + token);
        var response = new MockHttpServletResponse();
        filters.doFilter(request, response, (req, res) -> response.setStatus(204));
        return response.getStatus();
    }
}
