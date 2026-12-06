package io.terrakube.api.plugin.security.rbac;

import io.terrakube.api.rs.project.access.ProjectAccess;
import io.terrakube.api.rs.team.Team;
import io.terrakube.api.rs.workspace.access.Access;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Role-based permission model inspired by HCP Terraform.
 * <p>
 * Predefined roles (stored in Team.role / Access.role):
 * <ul>
 *   <li><b>admin</b>  — full access to everything</li>
 *   <li><b>write</b>  — can plan AND apply, manage workspace settings</li>
 *   <li><b>plan</b>   — can queue plans but NOT apply</li>
 *   <li><b>read</b>   — read-only access</li>
 *   <li><b>custom</b> — falls back to the fine-grained boolean flags (planJob, approveJob, etc.)</li>
 * </ul>
 * <p>
 * For predefined roles, the boolean flags are ignored — the role determines all permissions.
 * For "custom" role, the individual boolean flags (planJob, approveJob, etc.) are used.
 * <p>
 * When a team/access has no role set (null or blank), it defaults to "custom" which
 * falls back to the boolean flags — this ensures backward compatibility for data
 * created before roles were introduced.
 */
@Slf4j
@Service
public class RbacV2Service implements RbacService {

    private static final String ROLE_ADMIN = "admin";
    private static final String ROLE_WRITE = "write";
    private static final String ROLE_PLAN = "plan";
    private static final String ROLE_READ = "read";
    private static final String ROLE_CUSTOM = "custom";

    // --- Organization-level (Team) checks ---

    @Override
    public boolean canManageWorkspace(Team team) {
        String role = normalizeRole(team.getRole());
        return switch (role) {
            case ROLE_ADMIN, ROLE_WRITE -> true;
            case ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> team.isManageWorkspace();
            default -> false;
        };
    }

    @Override
    public boolean canManageExecutionSettings(Team team) {
        String role = normalizeRole(team.getRole());
        return ROLE_ADMIN.equals(role) || (ROLE_CUSTOM.equals(role) && team.isManageWorkspace());
    }

    @Override
    public boolean canManageModule(Team team) {
        String role = normalizeRole(team.getRole());
        return switch (role) {
            case ROLE_ADMIN -> true;
            case ROLE_WRITE, ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> team.isManageModule();
            default -> false;
        };
    }

    @Override
    public boolean canManageProvider(Team team) {
        String role = normalizeRole(team.getRole());
        return switch (role) {
            case ROLE_ADMIN -> true;
            case ROLE_WRITE, ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> team.isManageProvider();
            default -> false;
        };
    }

    @Override
    public boolean canManageVcs(Team team) {
        String role = normalizeRole(team.getRole());
        return switch (role) {
            case ROLE_ADMIN -> true;
            case ROLE_WRITE, ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> team.isManageVcs();
            default -> false;
        };
    }

    @Override
    public boolean canManageTemplate(Team team) {
        String role = normalizeRole(team.getRole());
        return switch (role) {
            case ROLE_ADMIN -> true;
            case ROLE_WRITE, ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> team.isManageTemplate();
            default -> false;
        };
    }

    @Override
    public boolean canManageState(Team team) {
        String role = normalizeRole(team.getRole());
        return switch (role) {
            case ROLE_ADMIN, ROLE_WRITE -> true;
            case ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> team.isManageState();
            default -> false;
        };
    }

    @Override
    public boolean canManageCollection(Team team) {
        String role = normalizeRole(team.getRole());
        return switch (role) {
            case ROLE_ADMIN -> true;
            case ROLE_WRITE, ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> team.isManageCollection();
            default -> false;
        };
    }

    @Override
    public boolean canManagePolicies(Team team) {
        String role = normalizeRole(team.getRole());
        return switch (role) {
            case ROLE_ADMIN -> true;
            case ROLE_WRITE, ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> team.isManagePolicies();
            default -> false;
        };
    }

    /**
     * Organization-scoped announcement management is intentionally restricted to teams with the
     * {@code admin} role. Unlike workspace/module/policy permissions, {@link Team} does not define a
     * dedicated announcement flag column, so {@code custom} (and legacy null) roles are excluded.
     */
    @Override
    public boolean canManageAnnouncements(Team team) {
        return ROLE_ADMIN.equals(normalizeRole(team.getRole()));
    }

    @Override
    public boolean canPlanJob(Team team) {
        String role = normalizeRole(team.getRole());
        return switch (role) {
            case ROLE_ADMIN, ROLE_WRITE, ROLE_PLAN -> true;
            case ROLE_READ -> false;
            case ROLE_CUSTOM -> team.isPlanJob();
            default -> false;
        };
    }

    @Override
    public boolean canApproveJob(Team team) {
        String role = normalizeRole(team.getRole());
        return switch (role) {
            case ROLE_ADMIN, ROLE_WRITE -> true;
            case ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> team.isApproveJob();
            default -> false;
        };
    }

    @Override
    public boolean canManageJob(Team team) {
        // In V2, "manage job" means the team can either plan or approve
        return canPlanJob(team) || canApproveJob(team);
    }

    @Override
    public boolean canDestroyJob(Team team) {
        String role = normalizeRole(team.getRole());
        return switch (role) {
            case ROLE_ADMIN, ROLE_WRITE -> true;
            case ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> team.isDestroyJob();
            default -> false;
        };
    }

    // --- Workspace-level (Access) checks ---

    @Override
    public boolean canManageWorkspace(Access access) {
        String role = normalizeRole(access.getRole());
        return switch (role) {
            case ROLE_ADMIN, ROLE_WRITE -> true;
            case ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> access.isManageWorkspace();
            default -> false;
        };
    }

    @Override
    public boolean canManageState(Access access) {
        String role = normalizeRole(access.getRole());
        return switch (role) {
            case ROLE_ADMIN, ROLE_WRITE -> true;
            case ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> access.isManageState();
            default -> false;
        };
    }

    @Override
    public boolean canPlanJob(Access access) {
        String role = normalizeRole(access.getRole());
        return switch (role) {
            case ROLE_ADMIN, ROLE_WRITE, ROLE_PLAN -> true;
            case ROLE_READ -> false;
            case ROLE_CUSTOM -> access.isPlanJob();
            default -> false;
        };
    }

    @Override
    public boolean canApproveJob(Access access) {
        String role = normalizeRole(access.getRole());
        return switch (role) {
            case ROLE_ADMIN, ROLE_WRITE -> true;
            case ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> access.isApproveJob();
            default -> false;
        };
    }

    @Override
    public boolean canManageJob(Access access) {
        return canPlanJob(access) || canApproveJob(access);
    }

    @Override
    public boolean canDestroyJob(Access access) {
        String role = normalizeRole(access.getRole());
        return switch (role) {
            case ROLE_ADMIN, ROLE_WRITE -> true;
            case ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> access.isDestroyJob();
            default -> false;
        };
    }

    // --- Project-level (ProjectAccess) checks ---

    @Override
    public boolean canManageWorkspace(ProjectAccess access) {
        String role = normalizeRole(access.getRole());
        return switch (role) {
            case ROLE_ADMIN, ROLE_WRITE -> true;
            case ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> access.isManageWorkspace();
            default -> false;
        };
    }

    @Override
    public boolean canManageState(ProjectAccess access) {
        String role = normalizeRole(access.getRole());
        return switch (role) {
            case ROLE_ADMIN, ROLE_WRITE -> true;
            case ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> access.isManageState();
            default -> false;
        };
    }

    @Override
    public boolean canPlanJob(ProjectAccess access) {
        String role = normalizeRole(access.getRole());
        return switch (role) {
            case ROLE_ADMIN, ROLE_WRITE, ROLE_PLAN -> true;
            case ROLE_READ -> false;
            case ROLE_CUSTOM -> access.isPlanJob();
            default -> false;
        };
    }

    @Override
    public boolean canApproveJob(ProjectAccess access) {
        String role = normalizeRole(access.getRole());
        return switch (role) {
            case ROLE_ADMIN, ROLE_WRITE -> true;
            case ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> access.isApproveJob();
            default -> false;
        };
    }

    @Override
    public boolean canManageJob(ProjectAccess access) {
        return canPlanJob(access) || canApproveJob(access);
    }

    @Override
    public boolean canDestroyJob(ProjectAccess access) {
        String role = normalizeRole(access.getRole());
        return switch (role) {
            case ROLE_ADMIN, ROLE_WRITE -> true;
            case ROLE_PLAN, ROLE_READ -> false;
            case ROLE_CUSTOM -> access.isDestroyJob();
            default -> false;
        };
    }

    @Override
    public boolean canManageProject(ProjectAccess access) {
        String role = normalizeRole(access.getRole());
        return switch (role) {
            case ROLE_ADMIN -> true;
            case ROLE_WRITE, ROLE_PLAN, ROLE_READ, ROLE_CUSTOM -> false;
            default -> false;
        };
    }

    // --- Helpers ---

    private String normalizeRole(String role) {
        if (role == null || role.isBlank()) {
            return ROLE_CUSTOM;
        }
        return role.toLowerCase().trim();
    }
}
