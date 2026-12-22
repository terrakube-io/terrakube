package io.terrakube.api.plugin.security.authentication.dex;

import io.terrakube.api.plugin.announcement.ServerTimeResponseFilter;
import io.terrakube.api.plugin.logs.StepLogResponses;
import io.terrakube.api.plugin.logs.StepLogService;
import io.terrakube.api.plugin.security.job.JobLogAccessService;
import io.terrakube.api.plugin.storage.controller.TerraformOutputController;
import io.terrakube.api.plugin.streaming.JobLogBroadcasterRegistry;
import io.terrakube.api.plugin.streaming.StreamingService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.DefaultCorsProcessor;
import org.springframework.web.filter.CorsFilter;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DexWebSecurityAdapterTest {

    private static final String ALLOWED_ORIGIN = "https://ui.example.com";
    private static final String SECOND_ALLOWED_ORIGIN = "https://admin.example.com";
    private static final String DISALLOWED_ORIGIN = "https://evil.example.com";
    private static final String TFOUTPUT_PATH = "/tfoutput/v1/organization/org-1/job/1/step/step-1";

    private final DexWebSecurityAdapter adapter = new DexWebSecurityAdapter();
    private final DefaultCorsProcessor corsProcessor = new DefaultCorsProcessor();

    @Test
    void corsConfigurationAllowsHeadMethodRangeHeaderAndExposesContentRange() {
        CorsConfigurationSource source = adapter.corsConfigurationSource(ALLOWED_ORIGIN + "," + SECOND_ALLOWED_ORIGIN);
        MockHttpServletRequest request = new MockHttpServletRequest(HttpMethod.OPTIONS.name(), TFOUTPUT_PATH);

        CorsConfiguration config = source.getCorsConfiguration(request);

        assertThat(config).isNotNull();
        assertThat(config.getAllowCredentials()).isTrue();
        assertThat(config.getAllowedOrigins()).containsExactly(ALLOWED_ORIGIN, SECOND_ALLOWED_ORIGIN);
        assertThat(config.getAllowedMethods())
                .containsExactlyInAnyOrder("DELETE", "GET", "HEAD", "POST", "PATCH", "PUT", "OPTIONS");
        assertThat(config.getAllowedHeaders())
                .contains("Authorization", "Range", "Content-Type", "Accept", "Origin");
        assertThat(config.getExposedHeaders())
                .containsExactlyInAnyOrder(
                        StepLogResponses.INCOMPLETE_HEADER,
                        ServerTimeResponseFilter.SERVER_TIME_HEADER,
                        HttpHeaders.CONTENT_RANGE);
    }

    @Test
    void corsConfigurationRejectsDisallowedOriginMethodAndHeader() {
        CorsConfigurationSource source = adapter.corsConfigurationSource(ALLOWED_ORIGIN);
        CorsConfiguration config = source.getCorsConfiguration(
                new MockHttpServletRequest(HttpMethod.GET.name(), TFOUTPUT_PATH));

        assertThat(config).isNotNull();
        assertThat(config.checkOrigin(ALLOWED_ORIGIN)).isEqualTo(ALLOWED_ORIGIN);
        assertThat(config.checkOrigin(DISALLOWED_ORIGIN)).isNull();
        assertThat(config.checkHttpMethod(HttpMethod.HEAD)).isNotNull();
        assertThat(config.checkHttpMethod(HttpMethod.TRACE)).isNull();
        assertThat(config.checkHeaders(List.of("Authorization", "Range")))
                .containsExactlyInAnyOrder("Authorization", "Range");
        assertThat(config.checkHeaders(List.of("X-Disallowed-Header"))).isNull();
    }

    @Test
    void preflightForTfOutputHeadRequestSucceedsForAllowedOrigin() throws Exception {
        CorsConfigurationSource source = adapter.corsConfigurationSource(ALLOWED_ORIGIN);
        MockHttpServletRequest request = new MockHttpServletRequest(HttpMethod.OPTIONS.name(), TFOUTPUT_PATH);
        request.addHeader(HttpHeaders.ORIGIN, ALLOWED_ORIGIN);
        request.addHeader(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, HttpMethod.HEAD.name());
        request.addHeader(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "authorization");
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean isValid = corsProcessor.processRequest(source.getCorsConfiguration(request), request, response);

        assertThat(isValid).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo(ALLOWED_ORIGIN);
        assertThat(response.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isEqualTo("true");
        assertThat(response.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_METHODS)).contains("HEAD");
    }

    @Test
    void preflightForTfOutputRangeGetRequestSucceedsForAllowedOrigin() throws Exception {
        CorsConfigurationSource source = adapter.corsConfigurationSource(ALLOWED_ORIGIN);
        MockHttpServletRequest request = new MockHttpServletRequest(HttpMethod.OPTIONS.name(), TFOUTPUT_PATH);
        request.addHeader(HttpHeaders.ORIGIN, ALLOWED_ORIGIN);
        request.addHeader(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, HttpMethod.GET.name());
        request.addHeader(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "authorization, range");
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean isValid = corsProcessor.processRequest(source.getCorsConfiguration(request), request, response);

        assertThat(isValid).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo(ALLOWED_ORIGIN);
        assertThat(response.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isEqualTo("true");
        assertThat(response.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS))
                .containsIgnoringCase("range")
                .containsIgnoringCase("authorization");
    }

    @Test
    void actualTfOutputGetRequestExposesContentRangeAndExistingHeaders() throws Exception {
        CorsConfigurationSource source = adapter.corsConfigurationSource(ALLOWED_ORIGIN);
        MockHttpServletRequest request = new MockHttpServletRequest(HttpMethod.GET.name(), TFOUTPUT_PATH);
        request.addHeader(HttpHeaders.ORIGIN, ALLOWED_ORIGIN);
        request.addHeader(HttpHeaders.RANGE, "bytes=-2097152");
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean proceed = corsProcessor.processRequest(source.getCorsConfiguration(request), request, response);

        assertThat(proceed).isTrue();
        assertThat(response.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo(ALLOWED_ORIGIN);
        assertThat(response.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isEqualTo("true");
        assertThat(response.getHeader(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS))
                .contains(StepLogResponses.INCOMPLETE_HEADER)
                .contains(ServerTimeResponseFilter.SERVER_TIME_HEADER)
                .contains(HttpHeaders.CONTENT_RANGE);
    }

    @Test
    void preflightFromDisallowedOriginIsRejectedWithForbidden() throws Exception {
        CorsConfigurationSource source = adapter.corsConfigurationSource(ALLOWED_ORIGIN);
        MockHttpServletRequest request = new MockHttpServletRequest(HttpMethod.OPTIONS.name(), TFOUTPUT_PATH);
        request.addHeader(HttpHeaders.ORIGIN, DISALLOWED_ORIGIN);
        request.addHeader(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, HttpMethod.HEAD.name());
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean proceed = corsProcessor.processRequest(source.getCorsConfiguration(request), request, response);

        assertThat(proceed).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();
    }

    @Test
    void crossOriginHeadRequestThroughCorsFilterReturnsContentLengthAndCorsHeaders() throws Exception {
        StepLogService stepLogService = mock(StepLogService.class);
        StreamingService streamingService = mock(StreamingService.class);
        JobLogBroadcasterRegistry broadcasterRegistry = mock(JobLogBroadcasterRegistry.class);
        JobLogAccessService jobLogAccessService = mock(JobLogAccessService.class);
        when(jobLogAccessService.checkAccess(any(), any(), any(), any()))
                .thenReturn(JobLogAccessService.LogAccessResult.ALLOWED);
        when(streamingService.getCurrentLogs("step-1", "")).thenReturn("");
        when(stepLogService.resolve("org-1", "1", "step-1"))
                .thenReturn(StepLogService.StepLog.cached("0123456789".getBytes()));

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(
                        new TerraformOutputController(stepLogService, streamingService, broadcasterRegistry, jobLogAccessService))
                .addFilters(new CorsFilter(adapter.corsConfigurationSource(ALLOWED_ORIGIN)))
                .build();

        mockMvc.perform(head(TFOUTPUT_PATH)
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_LENGTH, "10"))
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, ALLOWED_ORIGIN))
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true"));
    }

    @Test
    void crossOriginIncompleteRangeGetThroughCorsFilterExposesContentRangeAndIncompleteHeader() throws Exception {
        StepLogService stepLogService = mock(StepLogService.class);
        StreamingService streamingService = mock(StreamingService.class);
        JobLogBroadcasterRegistry broadcasterRegistry = mock(JobLogBroadcasterRegistry.class);
        JobLogAccessService jobLogAccessService = mock(JobLogAccessService.class);
        when(jobLogAccessService.checkAccess(any(), any(), any(), any()))
                .thenReturn(JobLogAccessService.LogAccessResult.ALLOWED);
        when(streamingService.getCurrentLogs("step-1", "")).thenReturn("");
        when(stepLogService.resolve("org-1", "1", "step-1"))
                .thenReturn(StepLogService.StepLog.incompleteCached("0123456789".getBytes()));

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(
                        new TerraformOutputController(stepLogService, streamingService, broadcasterRegistry, jobLogAccessService))
                .addFilters(new CorsFilter(adapter.corsConfigurationSource(ALLOWED_ORIGIN)))
                .build();

        MvcResult result = mockMvc.perform(get(TFOUTPUT_PATH)
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .header(HttpHeaders.RANGE, "bytes=-3"))
                .andExpect(status().isPartialContent())
                .andExpect(header().string(HttpHeaders.CONTENT_RANGE, "bytes 7-9/10"))
                .andExpect(header().string(StepLogResponses.INCOMPLETE_HEADER, "true"))
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, ALLOWED_ORIGIN))
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true"))
                .andExpect(content().string("789"))
                .andReturn();

        String exposedHeaders = String.join(",",
                result.getResponse().getHeaders(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS));
        assertThat(exposedHeaders)
                .contains(HttpHeaders.CONTENT_RANGE)
                .contains(StepLogResponses.INCOMPLETE_HEADER)
                .contains(ServerTimeResponseFilter.SERVER_TIME_HEADER);
    }
}
