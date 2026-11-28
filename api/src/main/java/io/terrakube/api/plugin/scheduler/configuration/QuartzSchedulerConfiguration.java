package io.terrakube.api.plugin.scheduler.configuration;

import io.terrakube.api.plugin.datasource.DataSourceConfigurationProperties;
import io.terrakube.api.plugin.datasource.DataSourceType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.quartz.autoconfigure.QuartzProperties;
import org.springframework.boot.quartz.autoconfigure.SchedulerFactoryBeanCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.quartz.LocalDataSourceJobStore;

import java.util.Properties;

/**
 * Spring Boot's Quartz auto-configuration builds the scheduler from {@code spring.quartz.*}. This
 * customizer adds what those properties cannot express or what must keep its current value.
 */
@Configuration
public class QuartzSchedulerConfiguration {

    @Bean
    public SchedulerFactoryBeanCustomizer terrakubeSchedulerFactoryBeanCustomizer(
            QuartzProperties quartzProperties,
            DataSourceConfigurationProperties dataSourceConfigurationProperties,
            // Quartz JDBC rows are keyed by SCHED_NAME. Boot would otherwise name the scheduler after
            // its bean (quartzScheduler) and orphan every job and trigger row written under this name.
            @Value("${io.terrakube.api.plugin.scheduler.instanceName:schedulerFactoryBean}") String schedulerName,
            // Same property and default SchedulerThreadPoolValidation checks against the DB pool size.
            @Value("${io.terrakube.scheduler.thread-count:8}") int schedulerThreadCount) {
        return schedulerFactoryBean -> {
            schedulerFactoryBean.setSchedulerName(schedulerName);
            // setQuartzProperties replaces what Boot already set from spring.quartz.properties.*, so start from those.
            Properties properties = new Properties();
            properties.putAll(quartzProperties.getProperties());
            // Set explicitly so startup fails if Boot's JDBC store configuration did not apply,
            // instead of silently falling back to an unclustered in-memory store.
            properties.put("org.quartz.jobStore.class", LocalDataSourceJobStore.class.getName());
            // Forced: several API replicas share the tables, and an unclustered store would fire every job on each of them.
            properties.put("org.quartz.jobStore.isClustered", "true");
            properties.putIfAbsent("org.quartz.scheduler.instanceId", "AUTO");
            properties.put("org.quartz.threadPool.threadCount", String.valueOf(schedulerThreadCount));
            properties.put("org.quartz.jobStore.driverDelegateClass",
                    driverDelegateClass(dataSourceConfigurationProperties.getType()));
            schedulerFactoryBean.setQuartzProperties(properties);
        };
    }

    private static String driverDelegateClass(DataSourceType type) {
        return switch (type) {
            case SQL_AZURE -> "org.quartz.impl.jdbcjobstore.MSSQLDelegate";
            case POSTGRESQL -> "org.quartz.impl.jdbcjobstore.PostgreSQLDelegate";
            default -> "org.quartz.impl.jdbcjobstore.StdJDBCDelegate";
        };
    }
}
