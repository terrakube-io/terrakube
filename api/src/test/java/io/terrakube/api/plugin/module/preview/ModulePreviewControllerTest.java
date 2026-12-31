package io.terrakube.api.plugin.module.preview;

import io.terrakube.api.plugin.module.preview.ModulePreviewController.Request;
import io.terrakube.api.plugin.module.preview.ModulePreviewTransactions.Published;
import io.terrakube.api.plugin.module.preview.ModulePreviewTransactions.Source;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.common.storage.ModulePreviewObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ModulePreviewControllerTest {

    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID MODULE = UUID.randomUUID();
    private static final String DIGEST = "b".repeat(64);
    private static final String COMMIT = "a".repeat(40);
    private static final String VERSION = "1.5.0-preview.pr42.gaaaaaaaaaaaa";
    private static final Request REQUEST = new Request("feature/net", COMMIT, "1.5.0", "pr42");
    private static final Source SOURCE = new Source(OWNER, MODULE, "org", "network", "aws",
            "https://github.com/example/network", null, null, null, null);

    private final Authentication authentication = mock(Authentication.class);
    private final ModulePreviewTransactions transactions = mock(ModulePreviewTransactions.class);
    private final ModulePreviewCheckout checkout = mock(ModulePreviewCheckout.class);
    private final StorageTypeService storage = mock(StorageTypeService.class);
    private final ModulePreviewController controller = new ModulePreviewController(transactions, checkout, storage);

    @BeforeEach
    void setup() throws Exception {
        when(transactions.open(authentication, OWNER, MODULE)).thenReturn(SOURCE);
        when(checkout.snapshot(eq(SOURCE), eq(REQUEST.branch()), eq(COMMIT), any(), any()))
                .thenAnswer(call -> {
                    Path work = call.getArgument(3, Path.class);
                    assertThat(Files.getPosixFilePermissions(work))
                            .isEqualTo(PosixFilePermissions.fromString("rwx------"));
                    Files.writeString(call.getArgument(4, Path.class), "archive");
                    return DIGEST;
                });
        UUID id = UUID.randomUUID();
        when(transactions.publish(authentication, SOURCE, REQUEST.branch(), VERSION, COMMIT, DIGEST))
                .thenReturn(new Published(id, VERSION, COMMIT, DIGEST, true))
                .thenReturn(new Published(id, VERSION, COMMIT, DIGEST, false));
    }

    @Test
    void storesBeforePublishingAndReturnsTheExactPinOnRetry() throws Exception {
        String key = ModulePreviewObject.key(OWNER, MODULE, DIGEST);
        when(storage.registryObjectExists(key)).thenReturn(false, true);
        var response = controller.publish(OWNER, MODULE, REQUEST, authentication);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getHeaders().getCacheControl()).contains("no-store");
        assertThat(response.getBody()).isEqualTo(
                new ModulePreviewController.Result(VERSION, COMMIT, DIGEST, REQUEST.branch()));
        var sequence = inOrder(transactions, checkout, storage);
        var file = ArgumentCaptor.forClass(Path.class);
        sequence.verify(transactions).open(authentication, OWNER, MODULE);
        sequence.verify(checkout).snapshot(eq(SOURCE), eq(REQUEST.branch()), eq(COMMIT), any(), any());
        sequence.verify(transactions).checkUpload(authentication, SOURCE, REQUEST.branch(), VERSION, COMMIT, DIGEST);
        sequence.verify(storage).registryObjectExists(key);
        sequence.verify(storage).writeRegistryObject(eq(key),
                file.capture(), eq("application/zip"));
        sequence.verify(transactions).publish(authentication, SOURCE, REQUEST.branch(), VERSION, COMMIT, DIGEST);
        assertThat(file.getValue().getParent()).doesNotExist();
        var again = controller.publish(OWNER, MODULE, REQUEST, authentication);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(again.getBody()).isEqualTo(response.getBody());
        verify(storage, times(1)).writeRegistryObject(eq(key), any(), eq("application/zip"));
        verify(checkout, times(2)).snapshot(eq(SOURCE), eq(REQUEST.branch()), eq(COMMIT), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"refs/heads/main", "feature:main", "-main", "feature//a", "name.lock/x", "main\n"})
    void invalidInputDoesNotLoadAnySource(String branch) {
        var request = new Request(branch, COMMIT, "1.0.0", "pr1");
        assertThatThrownBy(() -> controller.publish(OWNER, MODULE, request, authentication))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("400");
        verifyNoInteractions(transactions, checkout, storage);
    }

    @Test
    void missingPermissionNeverStartsCheckout() {
        when(transactions.open(authentication, OWNER, MODULE))
                .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> controller.publish(OWNER, MODULE, REQUEST, authentication))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
        verifyNoInteractions(checkout, storage);
    }

    @Test
    void movedBranchNeverWritesStorageOrVersion() throws Exception {
        doThrow(new ResponseStatusException(HttpStatus.CONFLICT)).when(checkout)
                .snapshot(any(), any(), any(), any(), any());
        assertThatThrownBy(() -> controller.publish(OWNER, MODULE, REQUEST, authentication))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        verifyNoInteractions(storage);
        verify(transactions, never()).publish(any(), any(), any(), any(), any(), any());
    }

    @Test
    void staleSourceAfterFetchDoesNotWriteAnything() throws Exception {
        var work = ArgumentCaptor.forClass(Path.class);
        doThrow(new ResponseStatusException(HttpStatus.CONFLICT)).when(transactions).checkUpload(
                authentication, SOURCE, REQUEST.branch(), VERSION, COMMIT, DIGEST);
        assertThatThrownBy(() -> controller.publish(OWNER, MODULE, REQUEST, authentication))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        verify(checkout).snapshot(eq(SOURCE), eq(REQUEST.branch()), eq(COMMIT), work.capture(), any());
        assertThat(work.getValue()).doesNotExist();
        verifyNoInteractions(storage);
        verify(transactions, never()).publish(any(), any(), any(), any(), any(), any());
    }

    @Test
    void aLateConflictCannotDeleteAnArchiveUsedByAnotherPublisher() {
        var key = ModulePreviewObject.key(OWNER, MODULE, DIGEST);
        var file = ArgumentCaptor.forClass(Path.class);
        doThrow(new ResponseStatusException(HttpStatus.CONFLICT)).when(transactions)
                .publish(authentication, SOURCE, REQUEST.branch(), VERSION, COMMIT, DIGEST);
        assertThatThrownBy(() -> controller.publish(OWNER, MODULE, REQUEST, authentication))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        verify(storage).writeRegistryObject(eq(key), file.capture(), eq("application/zip"));
        assertThat(file.getValue().getParent()).doesNotExist();
        verify(storage, never()).deleteRegistryObjects(any());
    }

    @Test
    void storageLookupFailureDoesNotExposeTheUpstreamBodyOrAssumeAMissingObject() {
        when(storage.registryObjectExists(any())).thenThrow(
                new ResponseStatusException(HttpStatus.BAD_GATEWAY, "sensitive upstream response"));
        assertThatThrownBy(() -> controller.publish(OWNER, MODULE, REQUEST, authentication))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("503")
                .hasMessageNotContaining("sensitive").hasNoCause();
        verify(storage, never()).writeRegistryObject(any(), any(), any());
        verify(transactions, never()).publish(any(), any(), any(), any(), any(), any());
    }

    @Test
    void storageFailureLeavesNoVersionOrTemporaryFilesAndRedactsBackendDetails() {
        var file = ArgumentCaptor.forClass(Path.class);
        doThrow(new IllegalStateException("sensitive upstream response"))
                .when(storage).writeRegistryObject(any(), file.capture(), any());
        assertThatThrownBy(() -> controller.publish(OWNER, MODULE, REQUEST, authentication))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("503")
                .hasMessageNotContaining("sensitive").hasNoCause();
        assertThat(file.getValue().getParent()).doesNotExist();
        verify(transactions, never()).publish(any(), any(), any(), any(), any(), any());
    }

    @Test
    void limitsConcurrentCheckoutsAndReturnsCapacityEvenAfterFailures() throws Exception {
        CountDownLatch started = new CountDownLatch(2);
        CountDownLatch finish = new CountDownLatch(1);
        Set<Path> work = java.util.Collections.synchronizedSet(new HashSet<>());
        doAnswer(call -> {
            work.add(call.getArgument(3));
            started.countDown();
            finish.await(10, TimeUnit.SECONDS);
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }).when(checkout).snapshot(any(), any(), any(), any(), any());

        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 2; i++) {
                threads.submit(() -> controller.publish(OWNER, MODULE, REQUEST, authentication));
            }
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                var busy = controller.publish(OWNER, MODULE, REQUEST, authentication);
                assertThat(busy.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                assertThat(busy.getHeaders().getFirst("Retry-After")).isEqualTo("5");
            } finally {
                finish.countDown();
            }
        }
        assertThat(work).hasSize(2).allSatisfy(directory -> assertThat(directory).doesNotExist());
        assertThatThrownBy(() -> controller.publish(OWNER, MODULE, REQUEST, authentication))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
    }
}
