package io.terrakube.registry.configuration;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Feign;
import feign.Request;
import feign.http2client.Http2Client;
import feign.jackson.JacksonDecoder;
import feign.jackson.JacksonEncoder;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.spring.autoconfigure.RestClientProperties;
import io.terrakube.registry.service.cache.RegistryChangeClient;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient;
import io.terrakube.registry.service.module.RegistryVcsClient;
import io.terrakube.registry.service.provider.RegistryProviderClient;
import io.terrakube.registry.service.ssh.SshHostKeyPinClient;
import io.terrakube.registry.service.token.RegistryTokenService;
import io.terrakube.registry.service.token.TokenStatusClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.TimeUnit;

@Slf4j
@Configuration
@EnableConfigurationProperties(RestClientProperties.class)
public class TerrakubeClientConfiguration {

    private final ObjectMapper feignObjectMapper;

    public TerrakubeClientConfiguration(ObjectMapper objectMapper) {
        this.feignObjectMapper = objectMapper.copy();
        this.feignObjectMapper.setSerializationInclusion(JsonInclude.Include.NON_NULL);
        this.feignObjectMapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @Bean
    public TerrakubeClient terrakubeClient(
            RestClientProperties restClientProperties,
            RegistryTokenService registryTokenService) {
        return buildFeignBuilder(restClientProperties, registryTokenService)
                .target(TerrakubeClient.class, restClientProperties.getUrl());
    }

    @Bean
    public TokenStatusClient tokenStatusClient(
            RestClientProperties restClientProperties,
            RegistryTokenService registryTokenService) {
        return buildFeignBuilder(restClientProperties, registryTokenService)
                .options(new Request.Options(5, TimeUnit.SECONDS, 5, TimeUnit.SECONDS, true))
                .target(TokenStatusClient.class, restClientProperties.getUrl());
    }

    @Bean
    public SshHostKeyPinClient sshHostKeyPinClient(
            RestClientProperties restClientProperties,
            RegistryTokenService registryTokenService) {
        return buildFeignBuilder(restClientProperties, registryTokenService)
                .options(new Request.Options(5, TimeUnit.SECONDS, 5, TimeUnit.SECONDS, true))
                .target(SshHostKeyPinClient.class, restClientProperties.getUrl());
    }

    @Bean
    public RegistryModuleCatalogClient registryModuleCatalogClient(
            RestClientProperties properties, RegistryTokenService tokens) {
        return buildFeignBuilder(properties, tokens)
                .options(new Request.Options(5, TimeUnit.SECONDS, 5, TimeUnit.SECONDS, false))
                .target(RegistryModuleCatalogClient.class, properties.getUrl());
    }

    @Bean
    public RegistryVcsClient registryVcsClient(
            RestClientProperties restClientProperties,
            RegistryTokenService registryTokenService) {
        return buildFeignBuilder(restClientProperties, registryTokenService)
                .target(RegistryVcsClient.class, restClientProperties.getUrl());
    }

    @Bean
    public RegistryProviderClient registryProviderClient(
            RestClientProperties restClientProperties,
            RegistryTokenService registryTokenService) {
        return buildFeignBuilder(restClientProperties, registryTokenService)
                .target(RegistryProviderClient.class, restClientProperties.getUrl());
    }

    @Bean
    public RegistryChangeClient registryChangeClient(
            RestClientProperties properties, RegistryTokenService tokens) {
        return buildFeignBuilder(properties, tokens)
                .options(new Request.Options(2, TimeUnit.SECONDS, 2, TimeUnit.SECONDS, false))
                .retryer(feign.Retryer.NEVER_RETRY)
                .target(RegistryChangeClient.class, properties.getUrl());
    }

    private Feign.Builder buildFeignBuilder(
            RestClientProperties restClientProperties,
            RegistryTokenService registryTokenService) {
        Feign.Builder builder = Feign.builder()
                .encoder(new JacksonEncoder(feignObjectMapper))
                .decoder(new JacksonDecoder(feignObjectMapper))
                .client(new Http2Client());

        if (restClientProperties.isEnableSecurity()) {
            builder.requestInterceptor(template ->
                    template.header("Authorization", "Bearer " + registryTokenService.generateInternalToken()));
        }
        return builder;
    }
}
