package io.terrakube.executor.configuration.security;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.generic.Resource;
import io.terrakube.client.model.organization.job.Job;
import io.terrakube.client.model.organization.job.JobAttributes;
import io.terrakube.client.model.organization.job.OrganizationData;
import io.terrakube.client.model.organization.job.Relationships;
import io.terrakube.client.model.organization.job.WorkspaceData;
import io.terrakube.client.model.organization.job.step.Step;
import io.terrakube.client.model.response.ResponseWithInclude;
import io.terrakube.executor.service.executor.ExecutorCapacityGate;
import io.terrakube.executor.service.executor.ExecutorJob;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.mode.bootstrap.ExecutorClaimClient;
import io.terrakube.executor.service.mode.online.OnlineModeServiceImpl;
import io.terrakube.executor.service.workspace.security.ExecutorTokenManager;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SecurityAdapterBootstrapTest {

    private static final String BOOTSTRAP_TOKEN = "tkb_abcdefghijklmnopqrstuvwxyz0123456789ABCDEF";

    @Configuration
    @EnableWebMvc
    @Import(SecurityAdapter.class)
    static class BootstrapWebConfig {
        @Bean
        ExecutorJob executorJob() {
            return mock(ExecutorJob.class);
        }

        @Bean
        ExecutorCapacityGate executorCapacityGate() {
            return new ExecutorCapacityGate();
        }

        @Bean
        TerrakubeClient terrakubeClient() {
            return mock(TerrakubeClient.class);
        }

        @Bean
        ExecutorClaimClient executorClaimClient() {
            return mock(ExecutorClaimClient.class);
        }

        @Bean
        ExecutorTokenManager executorTokenManager() {
            return new ExecutorTokenManager("http://api.example", (org.springframework.web.reactive.function.client.WebClient.Builder) null, 60);
        }

        @Bean
        OnlineModeServiceImpl onlineModeServiceImpl(
                ExecutorJob executorJob,
                ExecutorCapacityGate executorCapacityGate,
                ApplicationEventPublisher eventPublisher,
                TerrakubeClient terrakubeClient,
                ExecutorTokenManager executorTokenManager) {
            OnlineModeServiceImpl service =
                    new OnlineModeServiceImpl(executorJob, executorCapacityGate, eventPublisher, terrakubeClient);
            service.setExecutorTokenManager(executorTokenManager);
            return service;
        }
    }

    @Test
    void persistentBootstrapAuthAcceptsBootstrapTokenWithoutInternalSecret() throws Exception {
        AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.setEnvironment(new MockEnvironment()
                .withProperty("io.terrakube.executor.bootstrap-auth.enabled", "true")
                .withProperty("io.terrakube.executor.flags.ephemeral", "false"));
        context.register(BootstrapWebConfig.class);
        context.refresh();

        try {
            ExecutorClaimClient claimClient = context.getBean(ExecutorClaimClient.class);
            TerrakubeClient terrakubeClient = context.getBean(TerrakubeClient.class);
            ExecutorJob executorJob = context.getBean(ExecutorJob.class);

            TerraformJob claimed = new TerraformJob();
            claimed.setOrganizationId("org-1");
            claimed.setWorkspaceId("ws-1");
            claimed.setJobId("job-1");
            claimed.setStepId("step-1");
            claimed.setType("terraformPlan");
            claimed.setBranch("main");
            claimed.setWorkspaceToken("ws-jwt");
            claimed.setExecutorServiceToken("svc-jwt");
            claimed.setExecutorServiceTokenExpiresAtEpochSeconds(1800000000L);
            when(claimClient.claim(BOOTSTRAP_TOKEN)).thenReturn(claimed);
            when(terrakubeClient.getJobById("org-1", "job-1")).thenReturn(validJobResponse());

            Filter filterChain = context.getBean("springSecurityFilterChain", Filter.class);
            MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context)
                    .addFilters(filterChain)
                    .build();

            mockMvc.perform(post("/api/v1/terraform-rs")
                            .header("Authorization", "Bearer " + BOOTSTRAP_TOKEN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isAccepted());

            verify(executorJob, times(1)).createJob(any(TerraformJob.class));
        } finally {
            context.close();
        }
    }

    @Test
    void ephemeralBootstrapAuthDeniesInboundTerraformRsWithoutInternalSecret() throws Exception {
        AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.setEnvironment(new MockEnvironment()
                .withProperty("io.terrakube.executor.bootstrap-auth.enabled", "true")
                .withProperty("io.terrakube.executor.flags.ephemeral", "true"));
        context.register(BootstrapWebConfig.class);
        context.refresh();

        try {
            Filter filterChain = context.getBean("springSecurityFilterChain", Filter.class);
            MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context)
                    .addFilters(filterChain)
                    .build();

            mockMvc.perform(post("/api/v1/terraform-rs")
                            .header("Authorization", "Bearer " + BOOTSTRAP_TOKEN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isForbidden());

            verify(context.getBean(ExecutorJob.class), never()).createJob(any());
        } finally {
            context.close();
        }
    }

    private static ResponseWithInclude<Job, Step> validJobResponse() {
        JobAttributes attrs = new JobAttributes();
        attrs.setStatus("pending");
        Resource ws = new Resource();
        ws.setId("ws-1");
        ws.setType("workspace");
        WorkspaceData wsData = new WorkspaceData();
        wsData.setData(ws);
        Resource org = new Resource();
        org.setId("org-1");
        org.setType("organization");
        OrganizationData orgData = new OrganizationData();
        orgData.setData(org);
        Relationships rel = new Relationships();
        rel.setWorkspace(wsData);
        rel.setOrganization(orgData);
        Job job = new Job();
        job.setId("job-1");
        job.setType("job");
        job.setAttributes(attrs);
        job.setRelationships(rel);
        ResponseWithInclude<Job, Step> resp = new ResponseWithInclude<>();
        resp.setData(job);
        return resp;
    }
}
