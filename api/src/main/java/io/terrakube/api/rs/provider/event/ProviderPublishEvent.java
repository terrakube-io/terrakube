package io.terrakube.api.rs.provider.event;

import com.yahoo.elide.annotation.CreatePermission;
import com.yahoo.elide.annotation.DeletePermission;
import com.yahoo.elide.annotation.Include;
import com.yahoo.elide.annotation.ReadPermission;
import com.yahoo.elide.annotation.UpdatePermission;
import io.terrakube.api.rs.Organization;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Temporal;
import jakarta.persistence.TemporalType;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;

import java.sql.Types;
import java.util.Date;
import java.util.UUID;

/**
 * Who published, replaced, or deleted what, and when. Rows are written by the server only, are never changed, and
 * name the provider and version instead of referring to them, so they survive a delete.
 */
@ReadPermission(expression = "team view provider publish event")
@CreatePermission(expression = "NONE")
@UpdatePermission(expression = "NONE")
@DeletePermission(expression = "NONE")
@Include(rootLevel = false)
@Getter
@Setter
@Entity(name = "provider_publish_event")
// java.util.Date like the audit fields of every entity: Elide serializes it and the UI resource model types it so.
@SuppressWarnings("java:S2143")
public class ProviderPublishEvent {

    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne
    private Organization organization;

    @Enumerated(EnumType.STRING)
    @Column(name = "action")
    private ProviderPublishAction action;

    @Column(name = "provider_name")
    private String providerName;

    @Column(name = "version_number")
    private String versionNumber;

    @Column(name = "detail")
    private String detail;

    @Column(name = "actor")
    private String actor;

    @Temporal(TemporalType.TIMESTAMP)
    @Column(name = "created_date")
    private Date createdDate;
}
