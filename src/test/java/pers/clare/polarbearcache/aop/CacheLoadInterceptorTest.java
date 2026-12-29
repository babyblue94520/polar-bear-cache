package pers.clare.polarbearcache.aop;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.*;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.cache.interceptor.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import pers.clare.polarbearcache.EnablePolarBearCache;
import pers.clare.polarbearcache.impl.BasicCacheManager;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Runs real annotated methods, invalidating while the method body executes.
 */
class CacheLoadInterceptorTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(CacheApplication.class);

    @Test
    void cacheableDoesNotKeepValueInvalidatedWhileLoading() {
        runner.run(context -> {
            Service service = context.getBean(Service.class);
            Cache cache = context.getBean(CacheManager.class).getCache("cache");

            assertThat(service.find("key", () -> {
                service.evict("key");
                return "v1";
            })).isEqualTo("v1");
            assertThat(cache.get("key")).isNull();

            assertThat(service.find("key", () -> {
                service.save("key", "v2");
                return "v1";
            })).isEqualTo("v1");
            assertThat(cache.get("key")).isNull();

            assertThat(service.findNamed("key", () -> {
                service.clear();
                return "v1";
            })).isEqualTo("v1");
            assertThat(cache.get("key")).isNull();
        });
    }

    @Test
    void cacheableStillCachesAndNestedLoadsAreIndependent() {
        runner.run(context -> {
            Service service = context.getBean(Service.class);
            Cache cache = context.getBean(CacheManager.class).getCache("cache");

            assertThat(service.find("outer", () -> service.find("inner", () -> "v1"))).isEqualTo("v1");
            assertThat(cache.get("outer", String.class)).isEqualTo("v1");
            assertThat(cache.get("inner", String.class)).isEqualTo("v1");
            assertThat(service.find("outer", () -> "unused")).isEqualTo("v1");
        });
    }

    @Test
    void failedLoadDoesNotAffectLaterLoad() {
        runner.run(context -> {
            Service service = context.getBean(Service.class);
            Cache cache = context.getBean(CacheManager.class).getCache("cache");

            assertThatThrownBy(() -> service.find("key", () -> {
                throw new IllegalStateException("load failed");
            })).isInstanceOf(IllegalStateException.class);
            service.evict("key");
            assertThat(service.find("key", () -> "v2")).isEqualTo("v2");
            assertThat(cache.get("key", String.class)).isEqualTo("v2");
        });
    }

    /**
     * The cached value must match the source once all writers have finished.
     */
    @Test
    void concurrentWritesAndLoadsNeverLeaveOlderValue() {
        runner.run(context -> {
            Service service = context.getBean(Service.class);
            Cache cache = context.getBean(CacheManager.class).getCache("cache");
            AtomicInteger source = new AtomicInteger();
            AtomicInteger stale = new AtomicInteger();
            AtomicInteger loaded = new AtomicInteger();
            int writers = 3;
            CyclicBarrier begin = new CyclicBarrier(writers);
            CyclicBarrier end = new CyclicBarrier(writers, () -> {
                String cached = cache.get("key", String.class);
                if (cached != null) loaded.incrementAndGet();
                if (cached != null && !cached.equals(String.valueOf(source.get()))) stale.incrementAndGet();
            });
            ExecutorService executor = Executors.newFixedThreadPool(writers);
            try {
                List<Future<?>> tasks = new ArrayList<>();
                for (int i = 0; i < writers; i++) {
                    tasks.add(executor.submit(() -> {
                        for (int round = 0; round < 10_000; round++) {
                            begin.await(10, TimeUnit.SECONDS);
                            service.saveLater("key", () -> String.valueOf(source.incrementAndGet()));
                            service.find("key", () -> String.valueOf(source.get()));
                            end.await(10, TimeUnit.SECONDS);
                        }
                        return null;
                    }));
                }
                for (Future<?> task : tasks) task.get(30, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
            }
            assertThat(stale).hasValue(0);
            // Otherwise the check above proves nothing.
            assertThat(loaded).hasPositiveValue();
        });
    }

    @Test
    void cachingConfigurerSettingsAreKept() {
        runner.withUserConfiguration(ConfigurerConfiguration.class).run(context -> {
            CacheInterceptor interceptor = context.getBean(CacheInterceptor.class);
            assertThat(interceptor).isInstanceOf(CacheLoadInterceptor.class);
            assertThat(interceptor.getErrorHandler()).isInstanceOf(LoggingCacheErrorHandler.class);
            assertThat(interceptor.getKeyGenerator()).isSameAs(ConfigurerConfiguration.KEY_GENERATOR);

            context.getBean(Service.class).find("key", () -> "v1");
            assertThat(ConfigurerConfiguration.CACHE_MANAGER.getCache("cache").get("key", String.class)).isEqualTo("v1");
            assertThat(context.getBean("cacheManager", CacheManager.class).getCache("cache").get("key")).isNull();
        });
    }

    @Test
    void customInterceptorMustExtendOurs() {
        CacheInterceptor unsupported = new CacheInterceptor() {
        };
        CacheInterceptor extended = new CacheLoadInterceptor() {
        };
        for (CacheInterceptor custom : List.of(unsupported, extended)) {
            custom.setCacheOperationSource(new AnnotationCacheOperationSource());
        }
        runner.withBean("custom", CacheInterceptor.class, () -> unsupported).run(context ->
                assertThat(context).getFailure().hasMessageContaining(CacheLoadInterceptor.class.getName()));
        runner.withBean("custom", CacheInterceptor.class, () -> extended).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean("custom")).isSameAs(extended);
        });
        // AspectJ mode registers an aspect instead of an interceptor.
        runner.withBean("aspect", CacheAspectSupport.class, () -> {
            CacheAspectSupport aspect = new CacheAspectSupport() {
            };
            aspect.setCacheOperationSource(new AnnotationCacheOperationSource());
            return aspect;
        }).run(context ->
                assertThat(context).getFailure().hasMessageContaining(CacheLoadInterceptor.class.getName()));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EnableCaching
    @EnablePolarBearCache
    static class CacheApplication {
        @Bean
        Service service() {
            return new Service();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ConfigurerConfiguration implements CachingConfigurer {
        static final KeyGenerator KEY_GENERATOR = new SimpleKeyGenerator();
        static final CacheManager CACHE_MANAGER = new ConcurrentMapCacheManager();

        @Override
        public CacheManager cacheManager() {
            return CACHE_MANAGER;
        }

        @Override
        public KeyGenerator keyGenerator() {
            return KEY_GENERATOR;
        }

        @Override
        public CacheErrorHandler errorHandler() {
            return new LoggingCacheErrorHandler();
        }
    }

    static class Service {
        @Cacheable(cacheNames = "cache", key = "#p0", unless = "#result == null")
        public String find(String key, Supplier<String> loader) {
            return loader.get();
        }

        @Cacheable(cacheNames = "cache", key = "#p0", cacheManager = "cacheManager")
        public String findNamed(String key, Supplier<String> loader) {
            return loader.get();
        }

        @CachePut(cacheNames = "cache", key = "#p0")
        public String save(String key, String value) {
            return value;
        }

        @CachePut(cacheNames = "cache", key = "#p0")
        public String saveLater(String key, Supplier<String> writer) {
            return writer.get();
        }

        @CacheEvict(cacheNames = "cache", key = "#p0")
        public void evict(String key) {
        }

        @CacheEvict(cacheNames = "cache", allEntries = true)
        public void clear() {
        }
    }
}
