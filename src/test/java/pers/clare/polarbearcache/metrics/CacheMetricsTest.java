package pers.clare.polarbearcache.metrics;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.annotation.Cacheable;
import pers.clare.polarbearcache.PolarBearCache;
import pers.clare.polarbearcache.PolarBearCacheManager;
import pers.clare.polarbearcache.PolarBearCacheProperties;
import pers.clare.polarbearcache.annotation.CacheAlive;
import pers.clare.polarbearcache.impl.BasicCacheManager;
import pers.clare.polarbearcache.impl.CacheDependenciesImpl;
import pers.clare.polarbearcache.proccessor.CacheAnnotationFactory;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

public class CacheMetricsTest {

    private BasicCacheManager cacheManager;
    private CacheMetricsProvider metricsProvider;

    @BeforeEach
    void setUp() {
        PolarBearCacheProperties properties = new PolarBearCacheProperties();
        CacheAnnotationFactory factory = new CacheAnnotationFactory();
        CacheDependenciesImpl dependencies = new CacheDependenciesImpl();
        cacheManager = new BasicCacheManager(factory, properties, dependencies, null);
        metricsProvider = cacheManager.getMetricsProvider();
    }

    @Test
    void testHitsAndMisses() {
        Cache cache = cacheManager.getCache("test_cache");
        assertNotNull(cache);
        assertEquals(CacheAvailability.AVAILABLE, metricsProvider.getAvailability());

        // 1. Initial: miss
        Cache.ValueWrapper val1 = cache.get("k1");
        assertNull(val1);

        CacheStats stats = metricsProvider.getStats("test_cache");
        assertEquals(0, stats.getHitCount());
        assertEquals(1, stats.getMissCount());
        assertEquals(1, stats.getRequestCount());
        assertEquals(0.0, stats.getHitRate());
        assertEquals(1.0, stats.getMissRate());

        // 2. Put and Get: hit
        cache.put("k1", "v1");
        Cache.ValueWrapper val2 = cache.get("k1");
        assertNotNull(val2);
        assertEquals("v1", val2.get());

        stats = metricsProvider.getStats("test_cache");
        assertEquals(1, stats.getHitCount());
        assertEquals(1, stats.getMissCount());
        assertEquals(2, stats.getRequestCount());
        assertEquals(0.5, stats.getHitRate());
        assertEquals(0.5, stats.getMissRate());
        assertEquals(1, stats.getPutCount());

        // 3. get with type
        String val3 = cache.get("k1", String.class);
        assertEquals("v1", val3);

        stats = metricsProvider.getStats("test_cache");
        assertEquals(2, stats.getHitCount());
        assertEquals(1, stats.getMissCount());
    }

    @Test
    void testGetWithCallable() {
        Cache cache = cacheManager.getCache("callable_cache");
        AtomicInteger loaderCalls = new AtomicInteger();

        // 1. First get with callable: miss and loads
        String val1 = cache.get("k1", () -> {
            loaderCalls.incrementAndGet();
            return "loaded_v1";
        });
        assertEquals("loaded_v1", val1);
        assertEquals(1, loaderCalls.get());

        CacheStats stats = metricsProvider.getStats("callable_cache");
        assertEquals(0, stats.getHitCount());
        assertEquals(1, stats.getMissCount());

        // 2. Second get with callable: hit
        String val2 = cache.get("k1", () -> {
            loaderCalls.incrementAndGet();
            return "loaded_again";
        });
        assertEquals("loaded_v1", val2);
        assertEquals(1, loaderCalls.get()); // Loader was not called

        stats = metricsProvider.getStats("callable_cache");
        assertEquals(1, stats.getHitCount());
        assertEquals(1, stats.getMissCount());
        assertEquals(0.5, stats.getHitRate());
    }

    @Test
    void testCallableFailureCountsAsMiss() {
        Cache cache = cacheManager.getCache("callable_cache");
        IllegalStateException failure = new IllegalStateException("loader failed");

        Cache.ValueRetrievalException exception = assertThrows(Cache.ValueRetrievalException.class,
                () -> cache.get("k1", () -> {
                    throw failure;
                }));

        assertSame(failure, exception.getCause());
        CacheStats stats = metricsProvider.getStats("callable_cache");
        assertEquals(0, stats.getHitCount());
        assertEquals(1, stats.getMissCount());
        assertEquals(1, stats.getRequestCount());
    }

    @Test
    void testEvictAndClear() {
        Cache cache = cacheManager.getCache("evict_cache");
        cache.put("user:1", "alice");
        cache.put("user:2", "bob");
        cache.put("user:3", "carol");
        cache.put("dept:1", "hr");

        cache.evict("missing");
        cache.evict("regex:^missing:.*");
        assertEquals(0, metricsProvider.getStats("evict_cache").getEvictCount());

        cache.evict("user:1");
        assertNull(cache.get("user:1"));
        assertEquals(1, metricsProvider.getStats("evict_cache").getEvictCount());

        cache.evict("regex:^user:.*");
        assertNull(cache.get("user:2"));
        assertNull(cache.get("user:3"));
        assertEquals("hr", cache.get("dept:1", String.class));
        assertEquals(3, metricsProvider.getStats("evict_cache").getEvictCount());

        cache.clear();
        CacheStats stats = metricsProvider.getStats("evict_cache");
        assertEquals(1, stats.getClearCount());
        assertEquals(3, stats.getEvictCount());
        assertEquals(1, stats.getKeyEvictCount());
        assertEquals(2, stats.getRegexEvictCount());
        assertEquals(0, stats.getExpiredCount());
        assertNull(cache.get("dept:1"));
    }

    @Test
    void testCacheAliveExpirationCountsEntriesOnce() {
        CacheAnnotationFactory factory = new CacheAnnotationFactory();
        factory.postProcessBeforeInitialization(new ExpiringService(), "service");
        BasicCacheManager manager = new BasicCacheManager(factory,
                new PolarBearCacheProperties(), new CacheDependenciesImpl(), null);
        try {
            PolarBearCache cache = (PolarBearCache) manager.getCache("expiring");
            cache.put("a", "one");
            cache.put("b", "two");
            cache.expire(0);
            assertEquals(0, cache.getStats().getExpiredCount());

            cache.expire(Long.MAX_VALUE);
            cache.expire(Long.MAX_VALUE);
            assertNull(cache.get("a"));
            assertNull(cache.get("b"));
            CacheStats stats = manager.getMetricsProvider().getStats("expiring");
            assertEquals(2, stats.getExpiredCount());
            assertEquals(0, stats.getEvictCount());
            assertEquals(0, stats.getClearCount());
        } finally {
            manager.destroy();
        }
    }

    static class ExpiringService {
        @Cacheable("expiring")
        @CacheAlive("1m")
        public String find(String key) {
            return key;
        }
    }

    @Test
    void testEvictionCountsRemovalsAndSkipsReloads() {
        Cache cache = cacheManager.getCache("evict_cache");
        cache.put("user:1", "alice");
        cache.put("user:2", "bob");
        cacheManager.onEvict("evict_cache", (key, value) -> "user:1".equals(key) ? "updated" : null);

        cache.evict("regex:^user:.*");

        assertEquals("updated", cache.get("user:1", String.class));
        assertNull(cache.get("user:2"));
        assertEquals(1, metricsProvider.getStats("evict_cache").getEvictCount());
    }

    @Test
    void testMultipleCaches() {
        Cache cacheA = cacheManager.getCache("cache_a");
        Cache cacheB = cacheManager.getCache("cache_b");

        cacheA.put("a1", "v");
        cacheA.get("a1"); // hit
        cacheA.get("a2"); // miss

        cacheB.get("b1"); // miss
        cacheB.get("b2"); // miss

        CacheStats statsA = metricsProvider.getStats("cache_a");
        assertEquals(1, statsA.getHitCount());
        assertEquals(1, statsA.getMissCount());

        CacheStats statsB = metricsProvider.getStats("cache_b");
        assertEquals(0, statsB.getHitCount());
        assertEquals(2, statsB.getMissCount());

        Map<String, CacheStats> allStats = metricsProvider.getAllStats();
        assertTrue(allStats.containsKey("cache_a"));
        assertTrue(allStats.containsKey("cache_b"));
    }

    @Test
    void testDefensiveSnapshotOnNegativeOverflow() {
        CacheMetricsCollector collector = new CacheMetricsCollector("overflow_test");
        collector.recordHit();
        CacheStats stats = collector.toSnapshot();
        assertTrue(stats.getHitCount() >= 0);
        assertTrue(stats.getHitRate() >= 0.0);
        assertTrue(stats.getMissRate() >= 0.0);
    }

    @Test
    void testCacheManagerGetMetricsProvider() {
        assertSame(metricsProvider, cacheManager.getMetricsProvider());
    }

    @Test
    void testCustomImplementationsCanOmitMetrics() throws NoSuchMethodException {
        assertTrue(PolarBearCache.class.getMethod("getStats").isDefault());
        assertTrue(PolarBearCacheManager.class.getMethod("getMetricsProvider").isDefault());
        PolarBearCache legacyCache = mock(PolarBearCache.class);

        BasicCacheManager manager = new BasicCacheManager(new CacheAnnotationFactory(),
                new PolarBearCacheProperties(), new CacheDependenciesImpl(), null) {
            @Override
            protected PolarBearCache createCache(String name) {
                return "legacy".equals(name) ? legacyCache : super.createCache(name);
            }
        };
        try {
            manager.getCache("legacy");
            manager.getCache("instrumented");
            CacheMetricsProvider provider = manager.getMetricsProvider();

            assertEquals(0, provider.getStats("legacy").getRequestCount());
            assertEquals(0, provider.getStats("missing").getRequestCount());
            assertEquals(Set.of("instrumented"), provider.getAllStats().keySet());
        } finally {
            manager.destroy();
        }
    }
}
