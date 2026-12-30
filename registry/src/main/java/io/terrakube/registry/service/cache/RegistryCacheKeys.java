package io.terrakube.registry.service.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.cache.interceptor.KeyGenerator;
import org.springframework.cache.interceptor.SimpleKey;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Locale;

/**
 * Include a per-address generation in each version, download and details cache key. A request that
 * started before a publication may finish afterwards. Its old key can never refill the new cache.
 * Generations are local, bounded, and never reused, including when Caffeine evicts an idle one.
 */
@Configuration(proxyBeanMethods = false)
public class RegistryCacheKeys {

    private record Scope(String kind, String organization, String name, String provider) {}
    private record Key(Object generation, SimpleKey arguments) {}

    private final Cache<Scope, Object> generations = Caffeine.newBuilder()
            .maximumSize(16000).expireAfterAccess(Duration.ofMinutes(15)).build();

    @Bean
    public KeyGenerator moduleRegistryKeys() {
        return (target, method, args) -> key("module", args, (String) args[2]);
    }

    @Bean
    public KeyGenerator providerRegistryKeys() {
        return (target, method, args) -> key("provider", args, null);
    }

    private Object key(String kind, Object[] args, String provider) {
        Scope scope = scope(kind, (String) args[0], (String) args[1], provider);
        return new Key(generations.get(scope, ignored -> new Object()), new SimpleKey(args));
    }

    // A key for a module-scoped cache that a service fills by hand (not through @Cacheable), carrying the same
    // per-module generation the annotated caches use so a change hint invalidates it too. The first three
    // arguments are the organization, module and provider. Read it when fetching, and capture it before the
    // lookup it guards: a generation bumped while that lookup ran then leaves the stale entry under a key no
    // later read will build, so the next read misses and resolves afresh.
    public Object moduleKey(Object... arguments) {
        return key("module", arguments, (String) arguments[2]);
    }

    // Case-fold only the scope invalidated by a hint. Lookup keys retain every original argument.
    private static Scope scope(String kind, String organization, String name, String provider) {
        return new Scope(kind, lower(organization), lower(name), lower(provider));
    }

    private static String lower(String name) {
        return name == null ? null : name.toLowerCase(Locale.ROOT);
    }

    void invalidate(RegistryChangeClient.Change change) {
        generations.invalidate(scope(change.kind(), change.organization(), change.name(), change.provider()));
    }

    void reset() {
        generations.invalidateAll();
    }

    boolean hasEntries() {
        generations.cleanUp();
        return generations.estimatedSize() > 0;
    }
}
