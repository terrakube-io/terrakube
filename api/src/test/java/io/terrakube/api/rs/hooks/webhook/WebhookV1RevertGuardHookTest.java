package io.terrakube.api.rs.hooks.webhook;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;

import io.terrakube.api.plugin.vcs.WebhookProperties;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.webhook.Webhook;
import io.terrakube.api.rs.workspace.Workspace;

class WebhookV1RevertGuardHookTest {

    private WebhookProperties webhookProperties;
    private WebhookV1RevertGuardHook hook;
    private RequestScope requestScope;

    @BeforeEach
    void setUp() {
        webhookProperties = new WebhookProperties();
        hook = new WebhookV1RevertGuardHook();
        hook.webhookProperties = webhookProperties;
        requestScope = mock(RequestScope.class);
    }

    @Test
    void rejectsRevertFromTrueToFalseWhenV1Disabled() {
        webhookProperties.getV1().setDisabled(true);
        Webhook webhook = webhookFor(VcsType.BITBUCKET, false);
        ChangeSpec change = changeSpec("migratedV2", true, false);

        WebhookManagementException exception = assertThrows(WebhookManagementException.class,
                () -> hook.execute(Operation.UPDATE, TransactionPhase.PRESECURITY, webhook, requestScope,
                        Optional.of(change)));

        assertEquals(400, exception.getStatus());
        assertTrue(exception.getMessage().contains("Webhook v1 is disabled"));
    }

    @Test
    void allowsUntouchedV1WebhookUpdateWhenV1Disabled() {
        webhookProperties.getV1().setDisabled(true);
        Webhook webhook = webhookFor(VcsType.GITHUB, false);
        ChangeSpec unchanged = changeSpec("migratedV2", false, false);

        assertDoesNotThrow(() -> hook.execute(
                Operation.UPDATE, TransactionPhase.PRESECURITY, webhook, requestScope, Optional.of(unchanged)));
        assertDoesNotThrow(() -> hook.execute(
                Operation.UPDATE, TransactionPhase.PRESECURITY, webhook, requestScope, Optional.empty()));
    }

    @Test
    void allowsRevertWhenV1Enabled() {
        webhookProperties.getV1().setDisabled(false);
        Webhook webhook = webhookFor(VcsType.GITHUB, false);
        ChangeSpec change = changeSpec("migratedV2", true, false);

        assertDoesNotThrow(() -> hook.execute(
                Operation.UPDATE, TransactionPhase.PRESECURITY, webhook, requestScope, Optional.of(change)));
    }

    private Webhook webhookFor(VcsType vcsType, boolean migratedV2) {
        Vcs vcs = new Vcs();
        vcs.setVcsType(vcsType);
        Workspace workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setVcs(vcs);
        Webhook webhook = new Webhook();
        webhook.setWorkspace(workspace);
        webhook.setMigratedV2(migratedV2);
        return webhook;
    }

    private ChangeSpec changeSpec(String fieldName, Object original, Object modified) {
        ChangeSpec change = mock(ChangeSpec.class);
        when(change.getFieldName()).thenReturn(fieldName);
        when(change.getOriginal()).thenReturn(original);
        when(change.getModified()).thenReturn(modified);
        return change;
    }
}
