package io.terrakube.registry;

import io.restassured.RestAssured;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.client.WireMock;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ActiveProfiles("test")
class OpenRegistryApplicationTests {

	// One server per test JVM on a free port, so parallel builds cannot collide on a fixed one. It
	// outlives each class because cached Spring contexts keep pointing their API client at it.
	private static final WireMockServer API_SERVER = startApiServer();

	WireMockServer wireMockServer = API_SERVER;

	@LocalServerPort
	int port;

	private static WireMockServer startApiServer() {
		WireMockServer server = new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress("localhost"));
		server.start();
		return server;
	}

	@DynamicPropertySource
	static void apiUrl(DynamicPropertyRegistry registry) {
		registry.add("io.terrakube.client.url", API_SERVER::baseUrl);
	}

	@BeforeAll
	public void setUp() {
		RestAssured.port = port;
		WireMock.configureFor("localhost", API_SERVER.port());
	}

	@AfterAll
	public void resetServer() {
		API_SERVER.resetAll();
	}

	@Test
	void initLoad() {
		Assertions.assertThat(wireMockServer).isNotNull();
		Assertions.assertThat(wireMockServer.isRunning()).isTrue();
	}

}
