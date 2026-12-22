package io.terrakube.api.plugin.security.authentication.dex;

import io.terrakube.api.plugin.announcement.ServerTimeResponseFilter;
import io.terrakube.api.plugin.logs.StepLogResponses;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.DefaultCorsProcessor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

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

        corsProcessor.processRequest(source.getCorsConfiguration(request), request, response);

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

        corsProcessor.processRequest(source.getCorsConfiguration(request), request, response);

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
}
