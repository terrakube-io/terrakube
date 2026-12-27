package io.terrakube.api.rs.checks;

import com.yahoo.elide.annotation.UpdatePermission;
import io.terrakube.api.rs.module.Module;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.ssh.Ssh;
import io.terrakube.api.rs.template.Template;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Checks declared field policy only. Elide may also enforce hooks or permissions on the opposite side. */
class OrganizationFieldPermissionTest {

    @ParameterizedTest(name = "{0}.organization restricts ownership changes")
    @ValueSource(classes = {Workspace.class, Project.class, Module.class, Vcs.class, Ssh.class, Template.class})
    void ownerFieldFollowsWorkspacePolicy(Class<?> entity) throws NoSuchFieldException {
        var field = entity.getDeclaredField("organization");
        var permission = field.getAnnotation(UpdatePermission.class);
        assertNotNull(permission, () -> field + " has no field-level update permission");
        String expression = permission.expression().trim();
        assertTrue(expression.equals("user is a superuser") || expression.equals("NONE"),
                () -> field + " has a different ownership policy: " + expression);
    }
}
