package io.terrakube.api.rs.hooks.policy;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.annotation.UpdatePermission;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.notification.NotificationConfiguration;
import io.terrakube.api.rs.policy.PolicySet;
import io.terrakube.api.rs.vcs.Vcs;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PolicySetManageHookTest {

    private final PolicySetManageHook hook = new PolicySetManageHook();

    @Test
    void policySetHasExpectedHookBindingsAndOrgUpdatePermission() throws NoSuchFieldException {
        LifeCycleHookBinding[] bindings = PolicySet.class.getAnnotationsByType(LifeCycleHookBinding.class);
        assertTrue(Arrays.stream(bindings).anyMatch(binding ->
                binding.operation() == LifeCycleHookBinding.Operation.CREATE
                        && binding.phase() == LifeCycleHookBinding.TransactionPhase.PRECOMMIT
                        && binding.hook() == PolicySetManageHook.class));
        assertTrue(Arrays.stream(bindings).anyMatch(binding ->
                binding.operation() == LifeCycleHookBinding.Operation.UPDATE
                        && binding.phase() == LifeCycleHookBinding.TransactionPhase.PRECOMMIT
                        && binding.hook() == PolicySetManageHook.class));

        UpdatePermission orgUpdatePermission = PolicySet.class.getDeclaredField("organization")
                .getAnnotation(UpdatePermission.class);
        assertNotNull(orgUpdatePermission);
        assertEquals("user is a superuser", orgUpdatePermission.expression());
    }

    @Test
    void rejectsForeignOrgVcsAndNotificationConfigurationOnCreateAndUpdate() {
        Organization orgA = new Organization();
        orgA.setId(UUID.randomUUID());
        Organization orgB = new Organization();
        orgB.setId(UUID.randomUUID());

        PolicySet policySet = new PolicySet();
        policySet.setOrganization(orgA);

        Vcs foreignVcs = new Vcs();
        foreignVcs.setId(UUID.randomUUID());
        foreignVcs.setOrganization(orgB);
        policySet.setVcs(foreignVcs);

        PolicySetManagementException createVcsEx = assertThrows(PolicySetManagementException.class, () ->
                hook.execute(LifeCycleHookBinding.Operation.CREATE, LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                        policySet, null, Optional.empty()));
        assertEquals(HttpStatus.FORBIDDEN.value(), createVcsEx.getStatus());

        PolicySetManagementException updateVcsEx = assertThrows(PolicySetManagementException.class, () ->
                hook.execute(LifeCycleHookBinding.Operation.UPDATE, LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                        policySet, null, Optional.empty()));
        assertEquals(HttpStatus.FORBIDDEN.value(), updateVcsEx.getStatus());

        policySet.setVcs(null);
        NotificationConfiguration foreignNotification = new NotificationConfiguration();
        foreignNotification.setId(UUID.randomUUID());
        foreignNotification.setOrganization(orgB);
        policySet.setNotificationConfiguration(foreignNotification);

        PolicySetManagementException createNotifEx = assertThrows(PolicySetManagementException.class, () ->
                hook.execute(LifeCycleHookBinding.Operation.CREATE, LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                        policySet, null, Optional.empty()));
        assertEquals(HttpStatus.FORBIDDEN.value(), createNotifEx.getStatus());

        PolicySetManagementException updateNotifEx = assertThrows(PolicySetManagementException.class, () ->
                hook.execute(LifeCycleHookBinding.Operation.UPDATE, LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                        policySet, null, Optional.empty()));
        assertEquals(HttpStatus.FORBIDDEN.value(), updateNotifEx.getStatus());
    }

    @Test
    void allowsSameOrgAndNullRelationships() {
        Organization orgA = new Organization();
        orgA.setId(UUID.randomUUID());

        Vcs vcs = new Vcs();
        vcs.setId(UUID.randomUUID());
        vcs.setOrganization(orgA);

        NotificationConfiguration notification = new NotificationConfiguration();
        notification.setId(UUID.randomUUID());
        notification.setOrganization(orgA);

        PolicySet policySet = new PolicySet();
        policySet.setOrganization(orgA);
        policySet.setVcs(vcs);
        policySet.setNotificationConfiguration(notification);

        assertDoesNotThrow(() ->
                hook.execute(LifeCycleHookBinding.Operation.CREATE, LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                        policySet, null, Optional.empty()));
        assertDoesNotThrow(() ->
                hook.execute(LifeCycleHookBinding.Operation.UPDATE, LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                        policySet, null, Optional.empty()));

        policySet.setVcs(null);
        policySet.setNotificationConfiguration(null);
        assertDoesNotThrow(() ->
                hook.execute(LifeCycleHookBinding.Operation.UPDATE, LifeCycleHookBinding.TransactionPhase.PRECOMMIT,
                        policySet, null, Optional.empty()));
    }
}
