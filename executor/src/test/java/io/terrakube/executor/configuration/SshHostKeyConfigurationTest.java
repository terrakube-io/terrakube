package io.terrakube.executor.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.security.PublicKey;
import java.util.List;

import io.terrakube.common.ssh.VerifyingServerKeyDatabase;
import io.terrakube.executor.configuration.security.InternalSecretLoader;
import io.terrakube.executor.service.ssh.SshHostKeyPinClient;
import org.eclipse.jgit.transport.sshd.ServerKeyDatabase;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;

class SshHostKeyConfigurationTest {

    private static final String KEY =
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAfuCHKVTjquxvt6CM6tdG4SLp1Btn/nOeHHE5UOzRdf";

    @Test
    void redisDisabledBootsWithoutRedisAndUsesApiSshHostKeyPins() {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(Wiring.class)
                .web(WebApplicationType.NONE)
                .properties("ExecutorRedisEnabled=false", "LogViaApi=true")
                .properties("TerraformStateType=HttpTerraformStateImpl")
                .run()) {
            assertThat(context.getBeansOfType(RedisConnectionFactory.class)).isEmpty();
            assertThat(context.getBeansOfType(RedisTemplate.class)).isEmpty();

            VerifyingServerKeyDatabase db = context.getBean(VerifyingServerKeyDatabase.class);
            SshHostKeyPinClient pinClient = context.getBean(SshHostKeyPinClient.class);
            when(pinClient.getPin("git.example.com")).thenReturn(new SshHostKeyPinClient.PinnedHostKey(KEY));

            List<PublicKey> keys = db.lookup(
                    "git.example.com",
                    InetSocketAddress.createUnresolved("git.example.com", 22),
                    mock(ServerKeyDatabase.Configuration.class));
            assertThat(keys).hasSize(1);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({ SslAutoConfiguration.class, DataRedisAutoConfiguration.class })
    @Import({ RedisConfiguration.class, SshHostKeyConfiguration.class })
    static class Wiring {

        @Bean
        InternalSecretLoader internalSecretLoader() {
            return new InternalSecretLoader("", "");
        }

        @Bean
        SshHostKeyPinClient sshHostKeyPinClient() {
            return mock(SshHostKeyPinClient.class);
        }
    }
}
