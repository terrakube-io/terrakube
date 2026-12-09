package io.terrakube.api.plugin.json;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

class TerraformJsonControllerTest {

    private static final String RELEASES_URL = "https://releases.example.com/terraform/index.json";

    @SuppressWarnings("unchecked")
    private final RedisTemplate<String, Object> redisTemplate = Mockito.mock(RedisTemplate.class);

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, Object> valueOperations = Mockito.mock(ValueOperations.class);

    private final DownloadReleasesService downloadReleasesService = Mockito.mock(DownloadReleasesService.class);

    private final AtomicReference<File> downloadedFile = new AtomicReference<>();

    private TerraformJsonController controller() {
        TerraformJsonProperties properties = new TerraformJsonProperties();
        properties.setReleasesUrl(RELEASES_URL);
        when(redisTemplate.hasKey(anyString())).thenReturn(false);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        return new TerraformJsonController(properties, downloadReleasesService, redisTemplate);
    }

    @Test
    void removesTheTemporaryFolderAfterADownload() throws IOException {
        TerraformJsonController controller = controller();
        doAnswer(invocation -> {
            File file = invocation.getArgument(1);
            downloadedFile.set(file);
            Files.writeString(file.toPath(), "{\"versions\":{}}", StandardCharsets.UTF_8);
            return null;
        }).when(downloadReleasesService).downloadReleasesToFile(Mockito.eq(RELEASES_URL), any(File.class));

        ResponseEntity<String> response = controller.createToken();

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("{\"versions\":{}}", response.getBody());
        assertNotNull(downloadedFile.get());
        assertFalse(downloadedFile.get().getParentFile().exists());
    }

    @Test
    void removesTheTemporaryFolderWhenTheDownloadFails() throws IOException {
        TerraformJsonController controller = controller();
        doAnswer(invocation -> {
            File file = invocation.getArgument(1);
            downloadedFile.set(file);
            Files.writeString(file.toPath(), "{\"versions\":", StandardCharsets.UTF_8);
            throw new IllegalStateException("connection reset");
        }).when(downloadReleasesService).downloadReleasesToFile(Mockito.eq(RELEASES_URL), any(File.class));
        when(valueOperations.get("terraformReleasesResponseStale")).thenReturn("{\"versions\":{\"1.9.0\":{}}}");

        ResponseEntity<String> response = controller.createToken();

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("{\"versions\":{\"1.9.0\":{}}}", response.getBody());
        assertNotNull(downloadedFile.get());
        assertFalse(downloadedFile.get().getParentFile().exists());
    }
}
