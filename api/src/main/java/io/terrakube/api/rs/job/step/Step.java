package io.terrakube.api.rs.job.step;

import com.yahoo.elide.annotation.CreatePermission;
import com.yahoo.elide.annotation.DeletePermission;
import com.yahoo.elide.annotation.Exclude;
import com.yahoo.elide.annotation.Include;
import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.annotation.ReadPermission;
import com.yahoo.elide.annotation.UpdatePermission;
import io.terrakube.api.rs.hooks.step.StepDeliveryStateHook;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.LogStatus;

import jakarta.persistence.*;

import java.sql.Types;
import java.util.UUID;

@ReadPermission(expression = "team view job step OR team project limited view job step OR team limited view job step OR executor read job step OR user is an executor service OR user is a registry service")
@CreatePermission(expression = "user is a super service")
// A step is changed by the executor daemon that runs it, with a token that names it. The runner token of the
// step reads it but does not report on it: the code the step runs would be reporting its own result.
@UpdatePermission(expression = "user is a super service OR executor service manage job step")
@DeletePermission(expression = "user is a super service")
@Include(rootLevel = false)
@Getter
@Setter
@Entity(name = "step")
public class Step {

    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "step_number")
    private int stepNumber;

    @Exclude
    @Column(name = "dispatch_error", columnDefinition = "text")
    private String dispatchError;

    @Column(name = "name")
    private String name;

    @Column(name = "status")
    @Enumerated(EnumType.STRING)
    private JobStatus status;

    @Exclude
    @Column(name = "log_status")
    @Enumerated(EnumType.STRING)
    private LogStatus logStatus;

    @ReadPermission(expression = "team view job step OR team project limited view job step OR team limited view job step OR executor read job step OR user is an executor service")
    @Column(name = "output")
    private String output;

    @CreatePermission(expression = "user is a super service")
    @UpdatePermission(expression = "user is a super service OR executor service manage job step")
    @Column(name = "execution_duration_ms")
    private Long executionDurationMs;

    @CreatePermission(expression = "user is a super service")
    @UpdatePermission(expression = "user is a super service OR executor service manage job step")
    @Column(name = "execution_phase")
    private String executionPhase;

    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = StepDeliveryStateHook.class)
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRECOMMIT, hook = StepDeliveryStateHook.class)
    @Column(name = "delivery_state")
    @Enumerated(EnumType.STRING)
    private DeliveryState deliveryState = DeliveryState.NOT_DURABLE;

    @Column(name = "delivery_revision")
    private Long deliveryRevision;

    @Column(name = "delivery_timestamp")
    private Long deliveryTimestamp;

    @Exclude
    @Column(name = "lease_owner")
    private String leaseOwner;

    @Exclude
    @Column(name = "lease_until")
    private java.util.Date leaseUntil;

    @ManyToOne
    private Job job;

    @OneToMany(mappedBy = "step", cascade = CascadeType.REMOVE, orphanRemoval = true)
    private java.util.List<io.terrakube.api.rs.policy.PolicyEvaluation> policyEvaluation;
}
