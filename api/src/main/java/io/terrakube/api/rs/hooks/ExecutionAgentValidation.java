package io.terrakube.api.rs.hooks;

import com.yahoo.elide.core.exceptions.BadRequestException;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.agent.Agent;

public final class ExecutionAgentValidation {
    private ExecutionAgentValidation() {
    }

    public static void validate(Organization organization, Agent agent) {
        if (agent == null) {
            return;
        }
        if (organization == null || organization.getId() == null || agent.getOrganization() == null
                || !organization.getId().equals(agent.getOrganization().getId())) {
            throw new BadRequestException("The agent does not belong to this organization");
        }
    }
}
