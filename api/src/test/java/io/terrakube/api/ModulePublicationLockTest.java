package io.terrakube.api;

import io.terrakube.api.repository.ModuleRepository;
import io.terrakube.api.repository.ModuleShareRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModulePublicationLockTest extends PostgresServerApplicationTests {

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager manager;
    @Autowired ModuleShareRepository shares;
    @Autowired ModuleRepository modules;

    @Test
    void publishingLocksTheModuleButNotTheOrganization() {
        checkLock(id -> assertThat(modules.lockPreviewOwner(id)).isPresent());
    }

    @Test
    void sharingLocksTheModuleButNotTheOrganization() {
        checkLock(id -> assertThat(shares.lockOrigin(id)).isPresent());
    }

    private void checkLock(Consumer<UUID> lock) {
        UUID owner = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        UUID sibling = UUID.randomUUID();
        jdbc.update("insert into organization (id, name) values (?, ?)",
                owner.toString(), "org-" + owner.toString().substring(0, 8));
        try {
            createModule(target, owner);
            createModule(sibling, owner);
            var writer = new TransactionTemplate(manager);
            writer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                lock.accept(target);
                writer.executeWithoutResult(tx -> jdbc.queryForObject(
                        "select id from organization where id = ? for update nowait", String.class, owner.toString()));
                lockModule(writer, sibling);
                assertThatThrownBy(() -> lockModule(writer, target))
                        .cause().isInstanceOfSatisfying(SQLException.class,
                                cause -> assertThat(cause.getSQLState()).isEqualTo("55P03"));
            });
            lockModule(writer, target);
        } finally {
            jdbc.update("delete from module where organization_id = ?", owner.toString());
            jdbc.update("delete from organization where id = ?", owner.toString());
        }
    }

    private void createModule(UUID id, UUID owner) {
        jdbc.update("""
                insert into module (id, name, provider, source, organization_id)
                values (?, ?, 'aws', 'https://git.example.test/infra/test.git', ?)
                """, id.toString(), "vpc-" + id.toString().substring(0, 8), owner.toString());
    }

    private void lockModule(TransactionTemplate writer, UUID id) {
        writer.executeWithoutResult(tx -> jdbc.queryForObject(
                "select id from module where id = ? for update nowait", String.class, id.toString()));
    }
}
