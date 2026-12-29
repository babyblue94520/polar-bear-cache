package pers.clare.polarbearcache.impl;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import pers.clare.polarbearcache.*;
import pers.clare.polarbearcache.annotation.CacheAlive;
import pers.clare.polarbearcache.proccessor.CacheAnnotationFactory;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code @CacheAlive} settings must apply even if the cache was created before they were found.
 */
class CacheAliveOrderTest {
    private final CacheAnnotationFactory factory = new CacheAnnotationFactory();

    @Test
    void settingsApplyToExistingCache() {
        BasicCacheManager manager = manager(new PolarBearCacheProperties());
        try {
            BasicCache cache = (BasicCache) manager.getCache("cache");
            BasicCache other = (BasicCache) manager.getCache("other");
            cache.put("before", "value");
            assertSettings(cache, 0, false);

            factory.postProcessBeforeInitialization(new Service(), "service");
            assertSame(cache, manager.getCache("cache"));
            assertSettings(cache, 60_000, true);
            assertSettings(other, 0, false);
            // It was stored without a TTL, so its age is unknown.
            assertNull(cache.get("before"));

            cache.put("after", "value");
            assertEquals("value", cache.getValue("after"));
            cache.expire(System.currentTimeMillis() + 61_000);
            assertTrue(cache.store.isEmpty());
        } finally {
            manager.destroy();
        }
    }

    @Test
    void settingsReplaceDefaultDuration() {
        PolarBearCacheProperties properties = new PolarBearCacheProperties();
        properties.setDuration(Duration.ofSeconds(5));
        BasicCacheManager manager = manager(properties);
        try {
            BasicCache early = (BasicCache) manager.getCache("cache");
            assertSettings(early, 5_000, false);
            early.put("key", "value");
            factory.postProcessBeforeInitialization(new Service(), "service");
            assertSettings(early, 60_000, true);
            assertEquals("value", early.getValue("key"));
        } finally {
            manager.destroy();
        }
    }

    @Test
    void customCacheKeepsItsOwnSettings() {
        BasicCacheManager manager = new BasicCacheManager(factory, new PolarBearCacheProperties(), null, null) {
            @Override
            protected PolarBearCache createCache(String name) {
                return new TransactionCache(this, name, 1_000, false);
            }
        };
        manager.afterPropertiesSet();
        try {
            BasicCache cache = (BasicCache) manager.getCache("cache");
            factory.postProcessBeforeInitialization(new Service(), "service");
            assertSettings(cache, 1_000, false);
        } finally {
            manager.destroy();
        }
    }

    @Test
    void settingsOfLazyBeanApply() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(PolarBearCacheAutoConfiguration.class))
                .withUserConfiguration(Application.class)
                .run(context -> {
                    BasicCache cache = (BasicCache) context.getBean(CacheManager.class).getCache("cache");
                    assertSettings(cache, 0, false);
                    context.getBean(Service.class).find("key");
                    assertSettings(cache, 60_000, true);
                    assertNotNull(cache.get("key"));
                });
    }

    private BasicCacheManager manager(PolarBearCacheProperties properties) {
        BasicCacheManager manager = new BasicCacheManager(factory, properties, null, null);
        manager.afterPropertiesSet();
        return manager;
    }

    private static void assertSettings(BasicCache cache, long effectiveTime, boolean extension) {
        assertEquals(effectiveTime, cache.effectiveTime);
        assertEquals(extension, cache.extension);
    }

    @Configuration
    @EnableCaching
    @EnablePolarBearCache
    static class Application {
        @Bean
        @Lazy
        Service service() {
            return new Service();
        }
    }

    static class Service {
        @Cacheable(cacheNames = "cache", key = "#p0")
        @CacheAlive(value = "1m", extension = true)
        public String find(String key) {
            return key;
        }
    }
}
