package io.terrakube.api.plugin.subscription;

import com.fasterxml.jackson.databind.ObjectMapper;
import graphql.ExecutionInput;
import graphql.ExecutionResult;
import io.terrakube.api.plugin.security.federated.FederatedLookupService;
import io.terrakube.api.plugin.security.groups.dex.DexGroupServiceImpl;
import io.terrakube.api.plugin.security.user.dex.DexAuthenticatedUserImpl;
import io.terrakube.api.repository.AccessRepository;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.ProjectAccessRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.checks.membership.MembershipService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.reactivestreams.Publisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.liquibase.autoconfigure.LiquibaseAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.graphql.data.method.annotation.support.AnnotatedControllerConfigurer;
import org.springframework.graphql.execution.GraphQlSource;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import reactor.test.StepVerifier;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;

@SpringJUnitConfig(JobStatusSubscriptionPersistenceTest.Config.class)
@TestPropertySource(properties = {
        "io.terrakube.owner=fixture-owner", "io.terrakube.api.users.type=DEX", "io.terrakube.api.groups.type=DEX",
        "spring.liquibase.change-log=classpath:/db/changelog/changelog-demo.xml", "spring.jpa.open-in-view=false"
})
@MockitoBean(types = {FederatedLookupService.class, RedisTemplate.class, AccessRepository.class, ProjectAccessRepository.class})
class JobStatusSubscriptionPersistenceTest {

    @TestConfiguration(proxyBeanMethods = false)
    @ImportAutoConfiguration({HibernateJpaAutoConfiguration.class, LiquibaseAutoConfiguration.class})
    @EntityScan(basePackageClasses = Organization.class)
    @EnableTransactionManagement
    @EnableJpaRepositories(basePackageClasses = WorkspaceRepository.class,
            includeFilters = @Filter(type = FilterType.ASSIGNABLE_TYPE,
                    classes = {WorkspaceRepository.class, OrganizationRepository.class}))
    @Import({JobStatusSubscriptionResolver.class, MembershipService.class, DexAuthenticatedUserImpl.class,
            DexGroupServiceImpl.class, AnnotatedControllerConfigurer.class, ObjectMapper.class})
    static class Config {
        @Bean
        DataSource dataSource() {
            return new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        }

        @Bean
        GraphQlSource graph(AnnotatedControllerConfigurer configurer) {
            return GraphQlSource.schemaResourceBuilder()
                    .schemaResources(new ClassPathResource("graphql/subscriptions.graphqls"))
                    .configureRuntimeWiring(configurer).build();
        }

        @Bean
        RedisSerializer<JobStatusEvent> serializer() {
            return new SubscriptionRedisConfiguration().jobStatusEventSerializer();
        }
    }

    // Existing FinOps demo admin team. Its name differs from the configured instance owner.
    private static final String WORKSPACE = "71000000-0000-0000-0000-000000000060";
    private static final String ORGANIZATION = "71000000-0000-0000-0000-000000000001";

    @Autowired GraphQlSource graph;
    @Autowired RedisSerializer<JobStatusEvent> serializer;
    @MockitoBean RedisMessageListenerContainer listeners;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void teamMemberSubscribesWithoutAnAmbientTransaction(boolean organization) {
        String field = organization ? "organizationJobStatusChanged" : "jobStatusChanged";
        String argument = organization ? "organizationId" : "workspaceId";
        String query = "subscription($id: ID!) { " + field + "(" + argument + ": $id) { jobId workspaceId status } }";
        var topic = new ChannelTopic(organization ? "org-job-status:" + ORGANIZATION : "job-status:" + WORKSPACE);
        var event = new JobStatusEvent(42, WORKSPACE, "running");
        doAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            MessageListener listener = invocation.getArgument(0);
            listener.onMessage(new DefaultMessage(topic.getTopic().getBytes(UTF_8), serializer.serialize(event)), null);
            return null;
        }).when(listeners).addMessageListener(any(MessageListener.class), eq(topic));

        var jwt = Jwt.withTokenValue("fixture").header("alg", "test").issuer("https://issuer.invalid")
                .subject("member").claim("email", "member@example.invalid")
                .claim("groups", List.of("TERRAKUBE_ADMIN")).build();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new JwtAuthenticationToken(jwt, List.of()));
        SecurityContextHolder.setContext(context);
        try {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            var result = graph.graphQl().execute(ExecutionInput.newExecutionInput().query(query)
                    .variables(Map.of("id", organization ? ORGANIZATION : WORKSPACE)).build());
            assertTrue(result.getErrors().isEmpty(), () -> result.getErrors().toString());
            Publisher<ExecutionResult> stream = result.getData();
            StepVerifier.create(stream)
                    .assertNext(response -> {
                        assertTrue(response.getErrors().isEmpty(), () -> response.getErrors().toString());
                        assertEquals(Map.of(field, Map.of("jobId", 42, "workspaceId", WORKSPACE, "status", "running")),
                                response.getData());
                    })
                    .thenCancel()
                    .verify(Duration.ofSeconds(3));
            var listener = ArgumentCaptor.forClass(MessageListener.class);
            verify(listeners).addMessageListener(listener.capture(), eq(topic));
            verify(listeners).removeMessageListener(same(listener.getValue()), eq(topic));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
