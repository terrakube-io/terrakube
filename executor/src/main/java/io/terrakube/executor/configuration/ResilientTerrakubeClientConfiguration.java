package io.terrakube.executor.configuration;

import io.terrakube.client.TerrakubeClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.retry.RetryException;
import org.springframework.core.retry.RetryListener;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryState;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.core.retry.Retryable;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;

/**
 * Wraps the auto-configured TerrakubeClient bean in a retrying proxy, transparently, so a brief
 * api blip (rolling deploy, pod restart) doesn't immediately and permanently fail an otherwise-
 * healthy job's synchronous calls back to the api.
 *
 * Must be a BeanPostProcessor, not a second @Bean of type TerrakubeClient: the library's
 * auto-configuration is class-level @ConditionalOnMissingBean(TerrakubeClient.class), so a
 * competing bean definition makes Spring skip that whole class - including the original bean
 * this would depend on - causing a startup failure. Wrapping after the fact avoids that.
 *
 * A JDK dynamic proxy driven by Spring's RetryTemplate rather than @Retryable: TerrakubeClient is
 * an interface from an external jar, so it cannot be annotated, and @Retryable is AOP-proxy-based
 * so self-invocation would silently skip it - the same class of bug already hit with
 * @Transactional.
 *
 * Retries every method uniformly, including createStep/createHistory. This only targets
 * connections that never established (request never reached the server); a request that reached
 * the server and succeeded but lost its response could in theory duplicate a create on retry.
 */
@Slf4j
@Configuration
public class ResilientTerrakubeClientConfiguration {

    private static final int MAX_ATTEMPTS = 3;
    private static final Duration INITIAL_BACKOFF = Duration.ofSeconds(1);

    // static is required: BeanPostProcessor beans must be instantiated very early in context
    // startup, before the declaring @Configuration class itself would normally be, and a
    // non-static @Bean method can't be invoked that early.
    @Bean
    static BeanPostProcessor terrakubeClientResilienceBeanPostProcessor() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (!(bean instanceof TerrakubeClient client)) {
                    return bean;
                }
                return Proxy.newProxyInstance(
                        TerrakubeClient.class.getClassLoader(),
                        new Class<?>[] { TerrakubeClient.class },
                        new RetryingInvocationHandler(client, MAX_ATTEMPTS, INITIAL_BACKOFF));
            }
        };
    }

    // Package-private: constructed directly (not via Spring) in tests, with a tiny backoff so
    // retry tests don't spend real seconds sleeping.
    static class RetryingInvocationHandler implements InvocationHandler {

        private final TerrakubeClient delegate;
        private final int maxAttempts;
        // Package-private so tests can check the delays without sleeping through them.
        final RetryTemplate retryTemplate;

        RetryingInvocationHandler(TerrakubeClient delegate, int maxAttempts, Duration initialBackoff) {
            this.delegate = delegate;
            this.maxAttempts = maxAttempts;
            this.retryTemplate = new RetryTemplate(RetryPolicy.builder()
                    .maxRetries(maxAttempts - 1L)
                    .delay(initialBackoff)
                    .multiplier(2)
                    // Whatever the TerrakubeClient call threw; reflection failures of the proxy
                    // itself are not retried.
                    .predicate(InvocationTargetException.class::isInstance)
                    .build());
            this.retryTemplate.setRetryListener(new RetryListener() {
                @Override
                public void onRetryableExecution(RetryPolicy retryPolicy, Retryable<?> retryable, RetryState retryState) {
                    int attempt = retryState.getExceptions().size();
                    if (!retryState.isSuccessful() && attempt < maxAttempts
                            && retryPolicy.shouldRetry(retryState.getLastException())) {
                        log.warn("Attempt {} of {} calling {} failed, retrying in {}: {}",
                                attempt, maxAttempts, retryable.getName(),
                                initialBackoff.multipliedBy(1L << (attempt - 1)),
                                retryState.getLastException().getCause().getMessage());
                    }
                }

                @Override
                public void onRetryPolicyInterruption(RetryPolicy retryPolicy, Retryable<?> retryable, RetryException exception) {
                    ((ClientCall) retryable).interrupted = true;
                }
            });
        }

        /** One proxied call; the listener marks it when the backoff was interrupted. */
        private final class ClientCall implements Retryable<Object> {

            private final Method method;
            private final Object[] args;
            private boolean interrupted;

            ClientCall(Method method, Object[] args) {
                this.method = method;
                this.args = args;
            }

            @Override
            public Object execute() throws Exception {
                return method.invoke(delegate, args);
            }

            @Override
            public String getName() {
                return "TerrakubeClient." + method.getName();
            }
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            ClientCall call = new ClientCall(method, args);
            try {
                return retryTemplate.execute(call);
            } catch (RetryException e) {
                if (!(e.getCause() instanceof InvocationTargetException failure)) {
                    throw e.getCause();
                }
                if (call.interrupted) {
                    // RetryTemplate restored the interrupt flag.
                    InterruptedException interrupted = new InterruptedException(e.getMessage());
                    interrupted.addSuppressed(failure.getCause());
                    throw new IllegalStateException("Interrupted while retrying a TerrakubeClient call", interrupted);
                }
                throw failure.getCause();
            }
        }
    }
}
