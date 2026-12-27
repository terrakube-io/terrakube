package io.terrakube.api.plugin.binary;

import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class BinaryCacheControllerTest {

    @Mock
    private BinaryCacheService binaryCacheService;
    @Mock
    private StorageTypeService storageTypeService;
    @Mock
    private JobRepository jobRepository;

    private BinaryCacheController controller;
    private MockMvc mockMvc;
    private UUID orgId;

    @BeforeEach
    void setUp() {
        orgId = UUID.randomUUID();
        ExecutorServiceScope scope = new ExecutorServiceScope(jobRepository);
        controller = new BinaryCacheController(binaryCacheService, storageTypeService, scope);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private JwtAuthenticationToken mockValidJobAuth() {
        return mockJobAuthWithStatus(JobStatus.running);
    }

    private JwtAuthenticationToken mockJobAuthWithStatus(JobStatus status) {
        Organization org = new Organization();
        org.setId(orgId);
        Job job = new Job();
        job.setId(42);
        job.setStatus(status);
        job.setOrganization(org);
        when(jobRepository.findById(42)).thenReturn(Optional.of(job));

        Jwt jwt = Jwt.withTokenValue("tok")
                .header("alg", "HS256")
                .claims(c -> c.putAll(Map.of(
                        "iss", "TerrakubeInternal",
                        "sub", "TerrakubeInternal (EXECUTOR)",
                        "organizationId", orgId.toString(),
                        "jobId", "42")))
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .build();
        return new JwtAuthenticationToken(jwt);
    }

    @Test
    void returnsReadyDownloadingFailedRateLimitedAndBadRequest() throws Exception {
        JwtAuthenticationToken auth = mockValidJobAuth();

        when(binaryCacheService.ensureBinary(42, "terraform", "1.9.5", "linux", "amd64", false))
                .thenReturn(new BinaryCacheService.BinaryCacheStatus(
                        "READY", "https://cdn.example/tf", "deadbeef", "/api/v1/internal/binaries/terraform/1.9.5/linux/amd64/content", null, null));
        mockMvc.perform(get("/api/v1/internal/binaries/terraform/1.9.5/linux/amd64").principal(auth))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.sha256").value("deadbeef"));

        when(binaryCacheService.ensureBinary(42, "tofu", "1.8.0", "linux", "arm64", false))
                .thenReturn(new BinaryCacheService.BinaryCacheStatus(
                        "DOWNLOADING", null, null, "/api/v1/internal/binaries/tofu/1.8.0/linux/arm64/content", 5, null));
        mockMvc.perform(get("/api/v1/internal/binaries/tofu/1.8.0/linux/arm64").principal(auth))
                .andExpect(status().isAccepted())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "5"))
                .andExpect(jsonPath("$.status").value("DOWNLOADING"));

        when(binaryCacheService.ensureBinary(42, "opa", "1.0.0", "linux", "amd64", false))
                .thenReturn(new BinaryCacheService.BinaryCacheStatus(
                        "FAILED", null, null, null, null, "404 Not Found"));
        mockMvc.perform(get("/api/v1/internal/binaries/opa/1.0.0/linux/amd64").principal(auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"));

        when(binaryCacheService.ensureBinary(42, "infracost", "0.10.50", "linux", "amd64", false))
                .thenThrow(new BinaryCacheRateLimitException("rate limited"));
        mockMvc.perform(get("/api/v1/internal/binaries/infracost/0.10.50/linux/amd64").principal(auth))
                .andExpect(status().isTooManyRequests());

        when(binaryCacheService.ensureBinary(42, "bad", "1.0.0", "linux", "amd64", false))
                .thenThrow(new IllegalArgumentException("Unsupported tool"));
        mockMvc.perform(get("/api/v1/internal/binaries/bad/1.0.0/linux/amd64").principal(auth))
                .andExpect(status().isBadRequest());
    }

    @Test
    void streamsContentOrReturns404AndRejectsNonExecutorTokens() throws Exception {
        Jwt nonExecutorJwt = Jwt.withTokenValue("tok")
                .header("alg", "HS256")
                .claims(c -> c.put("iss", "Terrakube"))
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .build();
        mockMvc.perform(get("/api/v1/internal/binaries/terraform/1.9.5/linux/amd64")
                        .principal(new JwtAuthenticationToken(nonExecutorJwt)))
                .andExpect(status().isForbidden());

        JwtAuthenticationToken waitingAuth = mockJobAuthWithStatus(JobStatus.waitingApproval);
        mockMvc.perform(get("/api/v1/internal/binaries/terraform/1.9.5/linux/amd64").principal(waitingAuth))
                .andExpect(status().isForbidden());

        JwtAuthenticationToken auth = mockValidJobAuth();
        when(binaryCacheService.validateAndNormalizeCoordinates("terraform", "1.9.5", "linux", "amd64"))
                .thenReturn(new BinaryCacheService.Coordinates("terraform", "1.9.5", "linux", "amd64"));
        when(binaryCacheService.validateAndNormalizeCoordinates("terraform", "1.9.6", "linux", "amd64"))
                .thenReturn(new BinaryCacheService.Coordinates("terraform", "1.9.6", "linux", "amd64"));
        byte[] binBytes = "elf-binary".getBytes(StandardCharsets.UTF_8);
        when(binaryCacheService.trusted(org.mockito.ArgumentMatchers.any())).thenReturn(Optional.of("a".repeat(64)));
        when(storageTypeService.openCachedBinaryStream("terraform", "1.9.5", "linux", "amd64"))
                .thenReturn(Optional.of(new ByteArrayInputStream(binBytes)));

        ResponseEntity<StreamingResponseBody> resp = controller.streamBinaryContent("terraform", "1.9.5", "linux", "amd64", auth);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        resp.getBody().writeTo(out);
        assertArrayEquals(binBytes, out.toByteArray());

        when(storageTypeService.openCachedBinaryStream("terraform", "1.9.6", "linux", "amd64"))
                .thenReturn(Optional.empty());
        mockMvc.perform(get("/api/v1/internal/binaries/terraform/1.9.6/linux/amd64/content").principal(auth))
                .andExpect(status().isNotFound());
    }
}
