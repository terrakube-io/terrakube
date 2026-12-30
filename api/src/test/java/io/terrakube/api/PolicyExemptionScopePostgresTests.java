package io.terrakube.api;

import io.terrakube.api.plugin.policy.PolicyResolutionService;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.model.PolicyExemptionContext;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.policy.PolicyExemption;
import io.terrakube.api.rs.policy.PolicySet;
import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.workspace.Workspace;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.util.Date;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

@Transactional
class PolicyExemptionScopePostgresTests extends PostgresServerApplicationTests {

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private PolicyResolutionService resolution;

    @Test
    void activeExemptionsIncludeAllApplicableScopes() {
        PolicySet policy = policy();
        Project project = new Project();
        project.setName("platform");
        project.setOrganization(policy.getOrganization());
        entityManager.persist(project);

        Workspace first = workspace(policy, project, "first");
        Workspace sibling = workspace(policy, project, "sibling");
        Workspace standalone = workspace(policy, null, "standalone");
        exempt(policy, null, null, "ORG", null);
        exempt(policy, project, null, "PROJECT", "aws_instance.web[0]");
        exempt(policy, null, first, "WORKSPACE", "aws_instance.web[1]");
        exempt(policy, null, null, "EXPIRED", null).setExpiresAt(new Date(0));
        exempt(policy(), null, null, "OTHER-ORG", null);
        entityManager.flush();
        entityManager.clear();

        assertThat(resolution.resolveExemptionsForJob(job(first)))
                .extracting(PolicyExemptionContext::getTicketReference, PolicyExemptionContext::getResourceAddress)
                .containsExactlyInAnyOrder(tuple("ORG", null), tuple("PROJECT", "aws_instance.web[0]"),
                        tuple("WORKSPACE", "aws_instance.web[1]"));
        assertThat(resolution.resolveExemptionsForJob(job(sibling)))
                .extracting(PolicyExemptionContext::getTicketReference)
                .containsExactlyInAnyOrder("ORG", "PROJECT");
        assertThat(resolution.resolveExemptionsForJob(job(standalone)))
                .extracting(PolicyExemptionContext::getTicketReference)
                .containsExactly("ORG");
    }

    @Test
    void aDeletedWorkspaceDoesNotTurnItsExemptionIntoAnOrganizationExemption() {
        PolicySet policy = policy();
        Workspace target = workspace(policy, null, "retired");
        Workspace active = workspace(policy, null, "active");
        exempt(policy, null, target, "RETIRED", null);
        target.setDeleted(true);
        entityManager.flush();
        entityManager.clear();

        assertThat(resolution.resolveExemptionsForJob(job(active))).isEmpty();
    }

    private PolicySet policy() {
        Organization organization = new Organization();
        organization.setName("scope-" + UUID.randomUUID().toString().substring(0, 8));
        entityManager.persist(organization);
        PolicySet policy = new PolicySet();
        policy.setOrganization(organization);
        policy.setName("baseline");
        entityManager.persist(policy);
        return policy;
    }

    private Workspace workspace(PolicySet policy, Project project, String name) {
        Workspace workspace = new Workspace();
        workspace.setOrganization(policy.getOrganization());
        workspace.setProject(project);
        workspace.setName(name);
        workspace.setSource("https://example.invalid/team/repo.git");
        workspace.setBranch("main");
        workspace.setTerraformVersion("1.11.4");
        entityManager.persist(workspace);
        return workspace;
    }

    private PolicyExemption exempt(PolicySet policy, Project project, Workspace workspace,
                                    String ticket, String address) {
        PolicyExemption exemption = new PolicyExemption();
        exemption.setOrganization(policy.getOrganization());
        exemption.setPolicySet(policy);
        exemption.setProject(project);
        exemption.setWorkspace(workspace);
        exemption.setRuleId("owner-tag");
        exemption.setTicketReference(ticket);
        exemption.setJustification("Approved exception");
        exemption.setResourceAddress(address);
        entityManager.persist(exemption);
        return exemption;
    }

    private Job job(Workspace target) {
        Workspace workspace = workspaceRepository.findById(target.getId()).orElseThrow();
        Job job = new Job();
        job.setWorkspace(workspace);
        job.setOrganization(workspace.getOrganization());
        return job;
    }
}
