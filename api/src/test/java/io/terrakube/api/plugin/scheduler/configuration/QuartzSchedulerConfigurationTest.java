package io.terrakube.api.plugin.scheduler.configuration;

import io.terrakube.api.plugin.datasource.DataSourceConfigurationProperties;
import io.terrakube.api.plugin.datasource.DataSourceType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.quartz.autoconfigure.QuartzProperties;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.scheduling.quartz.SchedulerFactoryBean;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class QuartzSchedulerConfigurationTest {

    @Test
    void warnsAboutEverySpringQuartzValueItOverrides(CapturedOutput output) {
        QuartzProperties quartzProperties = new QuartzProperties();
        quartzProperties.setSchedulerName("custom");
        quartzProperties.getProperties().put("org.quartz.jobStore.isClustered", "false");
        quartzProperties.getProperties().put("org.quartz.threadPool.threadCount", "50");
        quartzProperties.getProperties().put("org.quartz.jobStore.driverDelegateClass",
                "org.quartz.impl.jdbcjobstore.StdJDBCDelegate");
        quartzProperties.getProperties().put("org.quartz.jobStore.class", "org.quartz.simpl.RAMJobStore");

        customize(quartzProperties);

        assertThat(output).contains(
                "Ignoring spring.quartz.scheduler-name=custom: the scheduler name is schedulerFactoryBean",
                "Ignoring spring.quartz.properties.org.quartz.jobStore.isClustered=false: Terrakube sets it to true",
                "Ignoring spring.quartz.properties.org.quartz.threadPool.threadCount=50: Terrakube sets it to 8",
                "Ignoring spring.quartz.properties.org.quartz.jobStore.driverDelegateClass="
                        + "org.quartz.impl.jdbcjobstore.StdJDBCDelegate: Terrakube sets it to "
                        + "org.quartz.impl.jdbcjobstore.PostgreSQLDelegate",
                "Ignoring spring.quartz.properties.org.quartz.jobStore.class=org.quartz.simpl.RAMJobStore");
    }

    @Test
    void staysQuietWhenSpringQuartzValuesMatchOrAreUnset(CapturedOutput output) {
        // What application.properties ships: isClustered=true matches the forced value.
        QuartzProperties quartzProperties = new QuartzProperties();
        quartzProperties.setSchedulerName("schedulerFactoryBean");
        quartzProperties.getProperties().put("org.quartz.jobStore.isClustered", "true");
        quartzProperties.getProperties().put("org.quartz.scheduler.instanceId", "AUTO");
        quartzProperties.getProperties().put("org.quartz.jobStore.clusterCheckinInterval", "20000");

        customize(quartzProperties);
        customize(new QuartzProperties());

        assertThat(output).doesNotContain("Ignoring spring.quartz");
    }

    private static void customize(QuartzProperties quartzProperties) {
        DataSourceConfigurationProperties dataSource = new DataSourceConfigurationProperties();
        dataSource.setType(DataSourceType.POSTGRESQL);
        new QuartzSchedulerConfiguration()
                .terrakubeSchedulerFactoryBeanCustomizer(quartzProperties, dataSource, "schedulerFactoryBean", 8)
                .customize(new SchedulerFactoryBean());
    }
}
