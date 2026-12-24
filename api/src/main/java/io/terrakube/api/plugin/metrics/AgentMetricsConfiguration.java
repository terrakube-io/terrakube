package io.terrakube.api.plugin.metrics;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.util.Optional;

// The Java agent installs a registry in Micrometer's global composite. Spring registers
// application meters on its own registry. Share the existing child, never the global parent.
@Configuration(proxyBeanMethods = false)
@Conditional(AgentMetricsConfiguration.AgentPresent.class)
class AgentMetricsConfiguration {
    private static Optional<MeterRegistry> agentRegistry() {
        return Metrics.globalRegistry.getRegistries().stream()
                .filter(registry -> registry.getClass().getName().endsWith(".OpenTelemetryMeterRegistry"))
                .findFirst();
    }

    static class AgentPresent implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return agentRegistry().isPresent();
        }
    }

    @Bean(destroyMethod = "")
    MeterRegistry agentMeterRegistry() {
        return agentRegistry().orElseThrow();
    }
}
