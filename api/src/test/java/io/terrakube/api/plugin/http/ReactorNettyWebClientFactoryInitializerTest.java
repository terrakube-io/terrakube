package io.terrakube.api.plugin.http;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ReactorNettyWebClientFactoryInitializerTest {

    @AfterEach
    void resetMaxIdleTime() {
        ReactorNettyWebClientFactory.maxIdleTime(ReactorNettyWebClientFactory.DEFAULT_MAX_IDLE_TIME);
    }

    private void initialize(MockEnvironment environment) {
        GenericApplicationContext context = new GenericApplicationContext();
        context.setEnvironment(environment);
        new ReactorNettyWebClientFactoryInitializer().initialize(context);
    }

    @Test
    void appliesTheConfiguredMaxIdleTime() {
        initialize(new MockEnvironment()
                .withProperty(ReactorNettyWebClientFactoryInitializer.MAX_IDLE_TIME_PROPERTY, "5s"));

        assertEquals(Duration.ofSeconds(5), ReactorNettyWebClientFactory.maxIdleTime());
    }

    @Test
    void readsAPlainNumberAsMilliseconds() {
        initialize(new MockEnvironment()
                .withProperty(ReactorNettyWebClientFactoryInitializer.MAX_IDLE_TIME_PROPERTY, "12000"));

        assertEquals(Duration.ofSeconds(12), ReactorNettyWebClientFactory.maxIdleTime());
    }

    @Test
    void keepsTheDefaultWhenThePropertyIsNotSet() {
        initialize(new MockEnvironment());

        assertEquals(ReactorNettyWebClientFactory.DEFAULT_MAX_IDLE_TIME, ReactorNettyWebClientFactory.maxIdleTime());
    }
}
