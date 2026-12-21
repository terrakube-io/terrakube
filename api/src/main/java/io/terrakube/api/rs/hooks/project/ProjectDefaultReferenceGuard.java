package io.terrakube.api.rs.hooks.project;

import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.project.Project;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.hibernate.Hibernate;
import org.hibernate.engine.spi.EntityEntry;
import org.hibernate.engine.spi.SessionImplementor;
import org.springframework.stereotype.Component;
import java.util.Objects;

@Component
@RequiredArgsConstructor
public class ProjectDefaultReferenceGuard {
    private final OrganizationRepository organizations;
    private final ProjectRepository projects;
    private final EntityManager entityManager;

    // The caller must hold the source organization's lock before checking the database.
    public void checkLocked(Project project, Organization source) {
        if (!projects.findOrganizationIdWithoutFlush(project.getId()).filter(source.getId()::equals).isPresent()) {
            throw new ProjectDeleteGuardException("The project's organization changed; retry the request.");
        }
        String projectId = project.getId().toString();
        if (projectId.equalsIgnoreCase(source.getDefault_project_id())
                || (!hasUnflushedDefaultProjectChange(source)
                        && organizations.findDefaultProjectId(source.getId())
                                .filter(projectId::equalsIgnoreCase).isPresent())) {
            throw new ProjectDeleteGuardException(
                    "This project is the organization's default project; change the default project first.");
        }
    }

    private boolean hasUnflushedDefaultProjectChange(Organization organization) {
        Organization managed = Hibernate.unproxy(organization, Organization.class);
        EntityEntry entry = entityManager.unwrap(SessionImplementor.class)
                .getPersistenceContextInternal().getEntry(managed);
        return entry != null && (!entry.isExistsInDatabase()
                || entry.getLoadedState() != null
                && !Objects.equals(managed.getDefault_project_id(),
                        entry.getLoadedValue("default_project_id")));
    }
}
