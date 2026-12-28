package io.terrakube.api;

import io.terrakube.api.plugin.json.DownloadReleasesService;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshPoller;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshProperties;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshTransactions;
import io.terrakube.api.plugin.scheduler.module.ModuleRefreshWorker;
import io.terrakube.api.repository.ModuleRepository;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.scheduling.ScheduledTasksEndpoint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.annotation.SchedulingConfiguration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@SpringBootTest(properties = { "spring.quartz.auto-startup=false",
        "io.terrakube.api.plugin.scheduler.instanceName=moduleRefreshSchedulingTests" })
@ActiveProfiles("test")
@DirtiesContext
@MockitoBean(name = "redisTemplate", types = RedisTemplate.class)
@MockitoBean(name = "redisMessageListenerContainer", types = RedisMessageListenerContainer.class)
@MockitoBean(types = DownloadReleasesService.class)
// Register tasks without running them against the demo modules.
@MockitoBean(name = "taskScheduler", types = TaskScheduler.class,
        answers = Answers.CALLS_REAL_METHODS, enforceOverride = true)
class ModuleRefreshSchedulingTests {

    private static final String POLLER_ENABLED = "io.terrakube.api.module.refresh.poller-enabled";

    @Test
    void testProfileDisablesThePoller(@Autowired ApplicationContext context) {
        assertPollRegistrations(context, 0);
    }

    @Nested
    @TestPropertySource(properties = POLLER_ENABLED + "=true")
    class Enabled {

        @Test
        void schedulesOnePollPerReplica(@Autowired ApplicationContext context) {
            assertPollRegistrations(context, 1);
        }
    }

    @Test
    void schedulesOnePollWhenThePropertyIsMissing() {
        // The test profile explicitly disables polling. Exercise the production default in isolation.
        new ApplicationContextRunner()
                .withInitializer(context -> context.setEnvironment(new MockEnvironment()))
                .withUserConfiguration(SchedulingConfiguration.class, ModuleRefreshPoller.class)
                .withBean(TaskScheduler.class, () -> mock(TaskScheduler.class, Answers.CALLS_REAL_METHODS))
                .withBean(ModuleRepository.class, () -> mock(ModuleRepository.class))
                .withBean(ModuleRefreshTransactions.class, () -> mock(ModuleRefreshTransactions.class))
                .withBean(ModuleRefreshWorker.class, () -> mock(ModuleRefreshWorker.class))
                .withBean("moduleRefreshExecutor", ThreadPoolTaskExecutor.class, () -> mock(ThreadPoolTaskExecutor.class))
                .withBean(ModuleRefreshProperties.class)
                .run(context -> {
                    assertThat(context.getEnvironment().containsProperty(POLLER_ENABLED)).isFalse();
                    assertPollRegistrations(context, 1);
                });
    }

    private static void assertPollRegistrations(ApplicationContext context, int expected) {
        assertThat(context.getBeansOfType(ModuleRefreshPoller.class)).hasSize(expected);
        var scheduler = context.getBean(ScheduledAnnotationBeanPostProcessor.class);
        var tasks = new ScheduledTasksEndpoint(List.of(scheduler)).scheduledTasks();
        assertThat(tasks.getFixedDelay())
                .extracting(task -> task.getRunnable().getTarget())
                .filteredOn((ModuleRefreshPoller.class.getName() + ".poll")::equals)
                .hasSize(expected);
    }
}
