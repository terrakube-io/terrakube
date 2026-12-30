package io.terrakube.api.rs.agent;

import com.yahoo.elide.annotation.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.hooks.agent.AgentReferenceHook;

import jakarta.persistence.*;

import java.sql.Types;
import java.util.UUID;

@ReadPermission(expression = "user is a superuser OR team view agent")
@CreatePermission(expression = "user is a superuser")
@UpdatePermission(expression = "user is a superuser")
@DeletePermission(expression = "user is a superuser")
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.DELETE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = AgentReferenceHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = AgentModeHook.class)
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PREFLUSH, hook = AgentModeHook.class)
@Include(rootLevel = false)
@Getter
@Setter
@Entity(name = "agent")
public class Agent {

    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "name")
    private String name;

    public enum DispatchMode { PUSH, PULL }

    @UpdatePermission(expression = "NONE")
    @Enumerated(EnumType.STRING)
    @Column(name = "dispatch_mode", nullable = false)
    private DispatchMode dispatchMode = DispatchMode.PUSH;

    @Column(name = "max_concurrency", nullable = false)
    private int maxConcurrency = 1;

    @Column(name = "url")
    private String url;

    @Column(name = "description")
    private String description;

    @UpdatePermission(expression = "NONE")
    @ManyToOne
    private Organization organization;
}
