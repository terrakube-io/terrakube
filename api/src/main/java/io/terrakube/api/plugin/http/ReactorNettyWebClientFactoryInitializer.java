package io.terrakube.api.plugin.http;

import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;

/**
 * Applies {@code io.terrakube.http.client.max-idle-time} to {@link ReactorNettyWebClientFactory} before any bean
 * builds a client from it. Registered in {@code META-INF/spring.factories}.
 */
public class ReactorNettyWebClientFactoryInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    static final String MAX_IDLE_TIME_PROPERTY = "io.terrakube.http.client.max-idle-time";

    @Override
    public void initialize(ConfigurableApplicationContext applicationContext) {
        Binder.get(applicationContext.getEnvironment())
                .bind(MAX_IDLE_TIME_PROPERTY, Duration.class)
                .ifBound(ReactorNettyWebClientFactory::maxIdleTime);
    }
}
