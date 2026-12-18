package io.terrakube.api.rs.hooks.project;

import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.project.Project;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class ProjectDefaultReferenceGuard {
    private final OrganizationRepository organizations;
    private final ProjectRepository projects;

    // The caller must hold the source organization's lock before checking the database.
    public void checkLocked(Project project, Organization source) {
        if (!projects.findOrganizationIdWithoutFlush(project.getId()).filter(source.getId()::equals).isPresent()) {
            throw new ProjectDeleteGuardException("The project's organization changed; retry the request.");
        }
        String projectId = project.getId().toString();
        if (projectId.equalsIgnoreCase(source.getDefault_project_id())
                || organizations.findDefaultProjectId(source.getId()).filter(projectId::equalsIgnoreCase).isPresent()) {
            throw new ProjectDeleteGuardException(
                    "This project is the organization's default project; change the default project first.");
        }
    }
}
