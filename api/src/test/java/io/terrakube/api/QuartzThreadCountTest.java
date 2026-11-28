package io.terrakube.api;

import io.terrakube.api.plugin.datasource.DataSourceConfigurationProperties;
import io.terrakube.api.plugin.datasource.DataSourceType;
import io.terrakube.api.plugin.scheduler.configuration.QuartzSchedulerConfiguration;
import org.junit.jupiter.api.Test;
import org.quartz.CronTrigger;
import org.quartz.JobKey;
import org.quartz.Trigger;
import org.quartz.TriggerKey;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.quartz.autoconfigure.QuartzProperties;
import org.springframework.boot.quartz.autoconfigure.SchedulerFactoryBeanCustomizer;
import org.springframework.scheduling.quartz.LocalDataSourceJobStore;
import org.springframework.scheduling.quartz.SchedulerFactoryBean;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class QuartzThreadCountTest extends ServerApplicationTests {

    @Autowired
    private SchedulerFactoryBean schedulerFactoryBean;

    @Test
    void springQuartzPropertiesReachTheLiveScheduler() {
        assertThat(quartzProperties(schedulerFactoryBean).getProperty("org.quartz.jobStore.clusterCheckinInterval"))
                .isEqualTo("20000");
    }

    @Test
    void fixedScheduleJobsAreRegisteredUnderTheirOriginalKeys() throws Exception {
        CronTrigger poller = (CronTrigger) scheduler.getTrigger(new TriggerKey("TerrakubeV2_NotificationOutboxPoller"));
        assertThat(poller.getCronExpression()).isEqualTo("0 * * ? * *");
        assertThat(poller.getJobKey()).isEqualTo(new JobKey("TerrakubeV2_NotificationOutboxPoller"));

        CronTrigger drift = (CronTrigger) scheduler.getTrigger(new TriggerKey("TerrakubeV2_PolicyDriftEvaluation"));
        assertThat(drift.getCronExpression()).isEqualTo("0 0 2 * * ?");
        assertThat(drift.getMisfireInstruction()).isEqualTo(CronTrigger.MISFIRE_INSTRUCTION_DO_NOTHING);

        for (String name : new String[] { "NotificationOutboxRetention", "RunTriggerEventPoller",
                "RunTriggerEventRetention", "RepoWebhookDeliveryPoller", "RepoWebhookDeliveryRetention",
                "DeleteJobLogStream", "PolicyEvaluationRetention" }) {
            Trigger trigger = scheduler.getTrigger(new TriggerKey("TerrakubeV2_" + name));
            assertThat(trigger).as(name).isInstanceOf(CronTrigger.class);
            assertThat(scheduler.getJobDetail(new JobKey("TerrakubeV2_" + name)).isDurable()).as(name).isTrue();
        }
    }

    @Test
    void clusteringCannotBeSwitchedOffThroughSpringQuartzProperties() {
        QuartzProperties quartzProperties = new QuartzProperties();
        quartzProperties.getProperties().put("org.quartz.jobStore.isClustered", "false");
        SchedulerFactoryBean factoryBean = new SchedulerFactoryBean();
        customizer(quartzProperties, DataSourceType.POSTGRESQL, "n", 8).customize(factoryBean);

        assertThat(quartzProperties(factoryBean).getProperty("org.quartz.jobStore.isClustered")).isEqualTo("true");
    }

    @Test
    void schedulerUsesTheConfiguredThreadCountByDefault() throws Exception {
        assertThat(scheduler.getMetaData().getThreadPoolSize()).isEqualTo(8);
    }

    @Test
    void schedulerKeepsItsNameAndClusteredJdbcStore() throws Exception {
        assertThat(scheduler.getSchedulerName()).isEqualTo("schedulerFactoryBean");
        assertThat(scheduler.getMetaData().getJobStoreClass()).isEqualTo(LocalDataSourceJobStore.class);
        assertThat(scheduler.getMetaData().isJobStoreClustered()).isTrue();
        assertThat(scheduler.isStarted()).isTrue();
    }

    @Test
    void schedulerFollowsAnOverriddenThreadCountAndName() {
        Properties quartzProperties = customize(DataSourceType.H2, "threadCountTest", 20);

        assertThat(quartzProperties.getProperty("org.quartz.threadPool.threadCount")).isEqualTo("20");
    }

    @Test
    void customizerKeepsSpringQuartzPropertiesAndPicksTheDriverDelegatePerDatabase() {
        assertThat(customize(DataSourceType.SQL_AZURE, "n", 8).getProperty("org.quartz.jobStore.driverDelegateClass"))
                .isEqualTo("org.quartz.impl.jdbcjobstore.MSSQLDelegate");
        assertThat(customize(DataSourceType.POSTGRESQL, "n", 8).getProperty("org.quartz.jobStore.driverDelegateClass"))
                .isEqualTo("org.quartz.impl.jdbcjobstore.PostgreSQLDelegate");
        for (DataSourceType type : new DataSourceType[] { DataSourceType.H2, DataSourceType.AWS, DataSourceType.GCP }) {
            assertThat(customize(type, "n", 8).getProperty("org.quartz.jobStore.driverDelegateClass"))
                    .isEqualTo("org.quartz.impl.jdbcjobstore.StdJDBCDelegate");
        }

        Properties properties = customize(DataSourceType.POSTGRESQL, "n", 8);
        assertThat(properties.getProperty("org.quartz.jobStore.clusterCheckinInterval")).isEqualTo("20000");
        assertThat(properties.getProperty("org.quartz.jobStore.isClustered")).isEqualTo("true");
        assertThat(properties.getProperty("org.quartz.scheduler.instanceId")).isEqualTo("AUTO");
        assertThat(properties.getProperty("org.quartz.jobStore.class")).isEqualTo(LocalDataSourceJobStore.class.getName());
    }

    @Test
    void customizerDefaultsClusteringWhenSpringQuartzPropertiesAreMissing() {
        SchedulerFactoryBean schedulerFactoryBean = new SchedulerFactoryBean();
        customizer(new QuartzProperties(), DataSourceType.H2, "n", 8).customize(schedulerFactoryBean);

        Properties properties = quartzProperties(schedulerFactoryBean);
        assertThat(properties.getProperty("org.quartz.jobStore.isClustered")).isEqualTo("true");
        assertThat(properties.getProperty("org.quartz.scheduler.instanceId")).isEqualTo("AUTO");
    }

    private Properties customize(DataSourceType type, String schedulerName, int threadCount) {
        QuartzProperties quartzProperties = new QuartzProperties();
        quartzProperties.getProperties().put("org.quartz.jobStore.isClustered", "true");
        quartzProperties.getProperties().put("org.quartz.scheduler.instanceId", "AUTO");
        quartzProperties.getProperties().put("org.quartz.jobStore.clusterCheckinInterval", "20000");
        SchedulerFactoryBean schedulerFactoryBean = new SchedulerFactoryBean();
        customizer(quartzProperties, type, schedulerName, threadCount).customize(schedulerFactoryBean);
        assertThat(ReflectionTestUtils.getField(schedulerFactoryBean, "schedulerName")).isEqualTo(schedulerName);
        return quartzProperties(schedulerFactoryBean);
    }

    private static SchedulerFactoryBeanCustomizer customizer(
            QuartzProperties quartzProperties, DataSourceType type, String schedulerName, int threadCount) {
        DataSourceConfigurationProperties dataSourceConfigurationProperties = new DataSourceConfigurationProperties();
        dataSourceConfigurationProperties.setType(type);
        return new QuartzSchedulerConfiguration().terrakubeSchedulerFactoryBeanCustomizer(
                quartzProperties, dataSourceConfigurationProperties, schedulerName, threadCount);
    }

    private static Properties quartzProperties(SchedulerFactoryBean schedulerFactoryBean) {
        return (Properties) ReflectionTestUtils.getField(schedulerFactoryBean, "quartzProperties");
    }
}
