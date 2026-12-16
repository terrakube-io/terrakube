package io.terrakube.api.rs.hooks.announcement;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.security.RequestScope;
import io.terrakube.api.plugin.announcement.PublicAnnouncementCacheService;
import io.terrakube.api.rs.announcement.Announcement;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class AnnouncementManageHookTest {

    @Test
    void postCommitCacheRefreshFailureDoesNotFailCommittedWrite() {
        PublicAnnouncementCacheService cacheService = mock(PublicAnnouncementCacheService.class);
        doThrow(new RuntimeException("transient db timeout")).when(cacheService).refresh();
        AnnouncementManageHook hook = new AnnouncementManageHook(cacheService);
        Announcement announcement = new Announcement();
        RequestScope scope = mock(RequestScope.class);

        assertDoesNotThrow(() -> hook.execute(
                Operation.CREATE, TransactionPhase.POSTCOMMIT, announcement, scope, Optional.empty()));
        verify(cacheService).refresh();
    }
}
