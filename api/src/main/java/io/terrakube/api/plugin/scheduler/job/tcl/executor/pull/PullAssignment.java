package io.terrakube.api.plugin.scheduler.job.tcl.executor.pull;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

/** Read-only projection for the scheduler's JPQL queries. Ownership changes use conditional SQL. */
@lombok.Getter
@Entity
@Immutable
@Table(name = "pull_assignment")
public class PullAssignment {
    @Id
    @Column(name = "offer_id")
    private String id;

    @Column(name = "workspace_id")
    private String workspaceId;

    private String phase;
}
