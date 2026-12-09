package pers.clare.polarbearcache;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Configuration;
import pers.clare.polarbearcache.impl.BasicCacheManager;

import static org.assertj.core.api.Assertions.assertThat;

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

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EnablePolarBearCache
    static class CacheApplication {
    }
}
