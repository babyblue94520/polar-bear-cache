package pers.clare.polarbearcache;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Configuration;
import pers.clare.polarbearcache.impl.BasicCacheManager;
import pers.clare.polarbearcache.metrics.CacheAvailability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class PolarBearCacheAutoConfigurationTest {
    @Test
    void usesPolarBearCacheManagerWhenBootCacheModuleIsPresent() {
        new ApplicationContextRunner()
                .withUserConfiguration(CacheApplication.class)
                .run(context -> {
                    assertThat(context).hasSingleBean(CacheManager.class);
                    assertThat(context.getBean(CacheManager.class)).isInstanceOf(BasicCacheManager.class);
                });
    }

    @Test
    void eventServiceIsOptional() {
        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(CacheApplication.class);

        runner.run(context -> assertThat(availability(context)).isEqualTo(CacheAvailability.AVAILABLE));
        // The mock reports itself as unavailable, which shows that the manager uses it.
        runner.withBean(PolarBearCacheEventService.class, () -> mock(PolarBearCacheEventService.class))
                .run(context -> assertThat(availability(context)).isEqualTo(CacheAvailability.EVENT_SERVICE_UNAVAILABLE));
    }

    private static CacheAvailability availability(ApplicationContext context) {
        return context.getBean(PolarBearCacheManager.class).getMetricsProvider().getAvailability();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EnablePolarBearCache
    static class CacheApplication {
    }
}
