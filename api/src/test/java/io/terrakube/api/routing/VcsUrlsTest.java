package io.terrakube.api.routing;

import com.sun.net.httpserver.HttpServer;
import io.terrakube.api.plugin.routing.PublicUrls;
import io.terrakube.api.plugin.token.dynamic.DynamicCredentialsService;
import io.terrakube.api.plugin.vcs.controller.VcsConfigurationController;
import io.terrakube.api.plugin.vcs.provider.azdevops.AzDevOpsTokenService;
import io.terrakube.api.plugin.vcs.provider.gitlab.GitLabTokenService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class VcsUrlsTest {

    @ParameterizedTest
    @CsvSource(textBlock = """
        '', private.example.com, '', '', https://private.example.com
        https://app.example.com, '', '', '', https://app.example.com/api
        https://app.example.com, private.example.com, '', '', https://private.example.com
        '', private.example.com, https://hooks.example.com/prod, '', https://private.example.com
        '', private.example.com, https://hooks.example.com, https://oauth.example.com:8443/callbacks, https://oauth.example.com:8443/callbacks
        https://app.example.com, '', https://hooks.example.com, https://oauth.example.com, https://oauth.example.com
        """)
    void uiAndTokenRequestsUseTheSameConfiguredBase(String publicUrl, String hostname, String webhookPublicUrl, String vcsPublicUrl,
            String expectedBase) throws Exception {
        List<Map<String, String>> requests = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String params = exchange.getRequestURI().getRawQuery();
            if (params == null) params = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(Arrays.stream(params.split("&"))
                    .map(part -> part.split("=", 2))
                    .collect(Collectors.toMap(part -> part[0], part -> URLDecoder.decode(part[1], StandardCharsets.UTF_8))));
            byte[] body = "{\"access_token\":\"test-token\",\"expires_in\":3600,\"refresh_token\":\"test-refresh\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "io.terrakube.public-url", publicUrl,
                    "io.terrakube.hostname", hostname,
                    "io.terrakube.webhook.public-url", webhookPublicUrl,
                    "io.terrakube.vcs.public-url", vcsPublicUrl)));
            context.registerBean(WebClient.Builder.class, WebClient::builder);
            context.getBeanFactory().registerSingleton("dynamicCredentialsService", mock(DynamicCredentialsService.class));
            context.register(PublicUrls.class, GitLabTokenService.class, AzDevOpsTokenService.class,
                    VcsConfigurationController.class);
            context.refresh();

            standaloneSetup(context.getBean(VcsConfigurationController.class)).build()
                    .perform(get("/vcs/v1/config"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.oauthBaseUrl").value(expectedBase));

            var gitlab = context.getBean(GitLabTokenService.class);
            var azure = context.getBean(AzDevOpsTokenService.class);
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            for (String callback : new String[] {null, "custom-callback"}) {
                requests.clear();
                gitlab.getAccessToken("vcs-id", "client", "secret", "code", callback, endpoint);
                gitlab.refreshAccessToken("vcs-id", "client", "secret", "refresh", callback, endpoint);
                azure.getAccessToken("vcs-id", "secret", "code", callback, endpoint);
                azure.refreshAccessToken("vcs-id", "secret", "refresh", callback, endpoint);
                assertEquals(4, requests.size());
                for (var request : requests) {
                    assertEquals(expectedBase + "/callback/v1/vcs/" + (callback == null ? "vcs-id" : callback),
                            request.get("redirect_uri"));
                }
                assertEquals("refresh_token", requests.get(1).get("grant_type"));
                assertEquals("refresh_token", requests.get(3).get("grant_type"));
            }
        } finally {
            server.stop(0);
        }
    }
}
