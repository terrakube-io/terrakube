package io.terrakube.api.plugin.scheduler.module;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.api.plugin.storage.StorageRetryMetrics;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.storage.local.LocalStorageTypeServiceImpl;
import io.terrakube.api.repository.ModuleVersionRepository;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.module.ModuleVersion;
import io.terrakube.common.storage.ModuleArchivePath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quartz.JobBuilder;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.Scheduler;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class DeleteStorageCacheJobTest {

    @Test
    void aJobWithoutAVersionStillDeletesTheWholeModule() throws Exception {
        StorageTypeService storage = mock(StorageTypeService.class);
        JobExecutionContext context = mock(JobExecutionContext.class);
        when(context.getJobDetail()).thenReturn(JobBuilder.newJob(DeleteStorageCacheJob.class)
                .usingJobData("moduleOrganization", "org").usingJobData("moduleName", "mod")
                .usingJobData("moduleProvider", "prov").build());

        new DeleteStorageCacheJob(storage, mock(ModuleVersionRepository.class)).execute(context);

        verify(storage).deleteModuleStorage("org", "mod", "prov");
        verifyNoMoreInteractions(storage);
    }

    @ParameterizedTest
    @ValueSource(strings = {"moved", "back", "deleted"})
    void aLateRunCanDeleteCommitArchivesOnlyAfterTheVersionRowIsGone(String tag) throws Exception {
        String oldCommit = "0123456789abcdef0123456789abcdef01234567";
        ModuleVersion row = new ModuleVersion();
        row.setId(UUID.randomUUID());
        row.setVersion("1.0.0");
        row.setCommit(tag.equals("back") ? oldCommit : "fedcba9876543210fedcba9876543210fedcba98");
        ModuleVersionRepository versions = mock(ModuleVersionRepository.class);
        when(versions.findById(row.getId())).thenReturn(tag.equals("deleted") ? Optional.empty() : Optional.of(row));
        String archives = ModuleArchivePath.ofCommit("1.0.0", row.getId().toString(), oldCommit);
        StorageTypeService storage = mock(StorageTypeService.class);
        JobExecutionContext context = cleanup(row, archives);

        new DeleteStorageCacheJob(storage, versions).execute(context);

        if (!tag.equals("back")) {
            String expected = tag.equals("deleted") ? row.getId().toString() : null;
            verify(storage).deleteModuleVersionStorage("org", "mod", "prov", "1.0.0", expected);
        }
        verifyNoMoreInteractions(storage);
        Trigger trigger = context.getTrigger();
        verify(context.getScheduler()).unscheduleJob(trigger.getKey());
    }

    private static JobExecutionContext cleanup(ModuleVersion row, String archives) {
        Scheduler scheduler = mock(Scheduler.class);
        Trigger trigger = TriggerBuilder.newTrigger().withIdentity("cleanup").build();
        JobExecutionContext context = mock(JobExecutionContext.class);
        when(context.getScheduler()).thenReturn(scheduler);
        when(context.getTrigger()).thenReturn(trigger);
        when(context.getJobDetail()).thenReturn(JobBuilder.newJob(DeleteStorageCacheJob.class)
                .usingJobData("versionOrganization", "org").usingJobData("versionModule", "mod")
                .usingJobData("versionProvider", "prov").usingJobData("version", "1.0.0")
                .usingJobData("versionId", row.getId().toString()).usingJobData("versionArchives", archives).build());

        return context;
    }

    @Test
    void anEmptyArchivePathCannotTriggerDeletion() {
        ModuleVersion row = new ModuleVersion();
        row.setId(UUID.randomUUID());
        StorageTypeService storage = mock(StorageTypeService.class);
        var job = new DeleteStorageCacheJob(storage, mock(ModuleVersionRepository.class));

        assertThatThrownBy(() -> job.execute(cleanup(row, ""))).isInstanceOf(JobExecutionException.class);
        verifyNoMoreInteractions(storage);
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void aDelayedDeleteKeepsTheCommitWhenItsTagReturnsDuringStorageIO(@TempDir Path home) throws Exception {
        String first = "0123456789abcdef0123456789abcdef01234567";
        ModuleVersion row = new ModuleVersion();
        row.setId(UUID.randomUUID());
        row.setVersion("1.0.0");
        row.setCommit("fedcba9876543210fedcba9876543210fedcba98");
        ModuleVersionRepository versions = mock(ModuleVersionRepository.class);
        when(versions.findById(row.getId())).thenReturn(Optional.of(row));
        String archives = ModuleArchivePath.ofCommit("1.0.0", row.getId().toString(), first);
        Path module = home.resolve(".terraform-spring-boot/local/modules/org/mod/prov");
        Path directory = module.resolve(ModuleArchivePath.of("1.0.0", row.getId().toString(), first, null));
        Path archive = Files.createDirectories(directory).resolve("module.zip");
        Files.writeString(archive, "original");
        Path legacy = Files.writeString(module.resolve("1.0.0/module.zip"), "unknown");
        var storage = spy(new LocalStorageTypeServiceImpl(new StorageRetryMetrics(new SimpleMeterRegistry())));
        doAnswer(call -> {
            // The job has checked that B is current. An outstanding disk operation completes after A returns.
            row.setCommit(first);
            row.setStatus(VersionStatus.deprecated);
            assertThat(archive).hasContent("original");
            return call.callRealMethod();
        }).when(storage).deleteModuleVersionStorage(eq("org"), eq("mod"), eq("prov"), eq("1.0.0"), nullable(String.class));

        String previous = System.setProperty("user.home", home.toString());
        try {
            new DeleteStorageCacheJob(storage, versions).execute(cleanup(row, archives));
        } finally {
            System.setProperty("user.home", previous);
        }
        assertThat(row.getStatus()).isEqualTo(VersionStatus.deprecated);
        assertThat(archive).hasContent("original");
        assertThat(legacy).doesNotExist();
    }
}
