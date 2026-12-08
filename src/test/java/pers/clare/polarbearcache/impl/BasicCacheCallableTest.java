package pers.clare.polarbearcache.impl;

import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;

import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BasicCacheCallableTest {

    @Test
    void callableLoadHonorsTtl() throws Exception {
        BasicCacheManager manager = mock(BasicCacheManager.class);
        when(manager.isCacheable()).thenReturn(true);
        BasicCache cache = new BasicCache(manager, "test", 30, false);
        AtomicInteger loads = new AtomicInteger();
        Callable<Integer> loader = loads::incrementAndGet;

        assertEquals(1, cache.get("key", loader));
        Thread.sleep(50);
        assertEquals(2, cache.get("key", loader));
        assertEquals(2, loads.get());
        assertEquals(1, cache.getStats().getExpiredCount());
    }

    @Test
    void failedLoaderLeavesExpirationForTheNextRemoval() {
        BasicCacheManager manager = mock(BasicCacheManager.class);
        when(manager.isCacheable()).thenReturn(true);
        BasicCache cache = new BasicCache(manager, "test", 60_000, false);
        cache.store.put("key", new BasicCacheValueWrapper("expired", 0));

        assertThrows(Cache.ValueRetrievalException.class, () -> cache.get("key", () -> {
            throw new IllegalStateException("load failed");
        }));
        assertEquals(0, cache.getStats().getExpiredCount());

        cache.putIfAbsent("key", "fresh");
        cache.expire(0);
        assertEquals("fresh", cache.getValue("key"));
        assertEquals(1, cache.getStats().getExpiredCount());
    }

    @Test
    void callableLoadDoesNotStoreWhenUnavailable() {
        BasicCacheManager manager = mock(BasicCacheManager.class);
        when(manager.isCacheable()).thenReturn(false);
        BasicCache cache = new BasicCache(manager, "test", 0, false);
        AtomicInteger loads = new AtomicInteger();
        Callable<Integer> loader = loads::incrementAndGet;

        assertEquals(1, cache.get("key", loader));
        assertEquals(2, cache.get("key", loader));
        assertEquals(2, loads.get());
    }
}
