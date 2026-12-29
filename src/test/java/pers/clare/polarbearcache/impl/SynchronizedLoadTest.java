package pers.clare.polarbearcache.impl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.cache.Cache;
import pers.clare.polarbearcache.PolarBearCacheProperties;
import pers.clare.polarbearcache.proccessor.CacheAnnotationFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Loaders of {@code sync = true} may use any cache, and still run once per key.
 */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SynchronizedLoadTest {
    private final BasicCacheManager manager = new BasicCacheManager(
            new CacheAnnotationFactory(), new PolarBearCacheProperties(), null, null);
    private final BasicCache cache = (BasicCache) manager.getCache("cache");
    private final ExecutorService executor = Executors.newCachedThreadPool();

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
        manager.destroy();
    }

    @Test
    void loaderCanLoadAnotherKeyOfTheSameBin() {
        // Both keys have the same hash code.
        assertEquals("Aa".hashCode(), "BB".hashCode());
        assertEquals("outer-inner", cache.get("Aa", () -> "outer-" + cache.get("BB", () -> "inner")));
        assertEquals("outer-inner", cache.getValue("Aa"));
        assertEquals("inner", cache.getValue("BB"));
        assertIdle();
    }

    @Test
    void loadersCanBeNestedDeeply() {
        assertEquals(200, load(200));
        for (int i = 0; i <= 200; i++) assertEquals(i, cache.getValue("key" + i));
        assertIdle();
    }

    private Integer load(int depth) {
        return cache.get("key" + depth, () -> depth == 0 ? 0 : load(depth - 1) + 1);
    }

    @Test
    void loaderCanChangeTheCache() {
        cache.put("BB", "old");
        assertEquals("v1", cache.get("Aa", () -> {
            cache.evict("BB");
            cache.put("C#", "other");
            return "v1";
        }));
        assertEquals("v1", cache.getValue("Aa"));
        assertNull(cache.get("BB"));
        assertEquals("other", cache.getValue("C#"));
    }

    @Test
    void loaderCanRequestItsOwnKey() {
        assertEquals("outer-inner", cache.get("key", () -> "outer-" + cache.get("key", () -> "inner")));
        assertEquals("outer-inner", cache.getValue("key"));
        assertIdle();
    }

    @Test
    void crossingLoadsOfUnrelatedKeysDoNotBlockEachOther() throws Exception {
        // Holding a bin during the load would deadlock: each loader needs the bin of the other.
        assertEquals("CB".hashCode(), "Ba".hashCode());
        CyclicBarrier bothLoading = new CyclicBarrier(2);
        Future<String> first = executor.submit(() -> cache.get("Aa", () -> {
            bothLoading.await(5, TimeUnit.SECONDS);
            return cache.get("Ba", () -> "v1");
        }));
        Future<String> second = executor.submit(() -> cache.get("CB", () -> {
            bothLoading.await(5, TimeUnit.SECONDS);
            return cache.get("BB", () -> "v2");
        }));
        assertEquals("v1", first.get(5, TimeUnit.SECONDS));
        assertEquals("v2", second.get(5, TimeUnit.SECONDS));
        assertIdle();
    }

    @Test
    void concurrentCallersShareOneLoad() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        for (int round = 0; round < 200; round++) {
            String key = "key" + round;
            calls.set(0);
            CyclicBarrier start = new CyclicBarrier(8);
            List<Future<Object>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                results.add(executor.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return cache.get(key, () -> {
                        Thread.yield();
                        calls.incrementAndGet();
                        return new Object();
                    });
                }));
            }
            Object expected = results.get(0).get(5, TimeUnit.SECONDS);
            for (Future<Object> result : results) assertSame(expected, result.get(5, TimeUnit.SECONDS));
            assertEquals(1, calls.get());
        }
        assertEquals(200, cache.getStats().getMissCount());
        assertEquals(1400, cache.getStats().getHitCount());
        assertIdle();
    }

    @Test
    void waitingCallerLoadsAgainAfterFailure() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Future<String> failing = startLoad(release, () -> {
            throw new IllegalStateException("load failed");
        });
        Future<String> waiting = startWaiting("v2");
        release.countDown();
        ExecutionException failure = assertThrows(ExecutionException.class, () -> failing.get(5, TimeUnit.SECONDS));
        assertInstanceOf(Cache.ValueRetrievalException.class, failure.getCause());
        assertEquals("v2", waiting.get(5, TimeUnit.SECONDS));
        assertEquals("v2", cache.getValue("key"));
        assertIdle();
    }

    @Test
    void evictionDoesNotWaitAndWaitingCallerLoadsAgain() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Future<String> stale = startLoad(release, () -> "v1");
        Future<String> waiting = startWaiting("v2");
        executor.submit(() -> cache.evict("key")).get(5, TimeUnit.SECONDS);
        release.countDown();
        assertEquals("v1", stale.get(5, TimeUnit.SECONDS));
        assertEquals("v2", waiting.get(5, TimeUnit.SECONDS));
        assertEquals("v2", cache.getValue("key"));
        assertIdle();
    }

    @Test
    void valueWrittenDuringTheLoadIsKept() {
        assertEquals("v1", cache.get("key", () -> {
            cache.put("key", "v2");
            return "v1";
        }));
        assertEquals("v2", cache.getValue("key"));

        cache.evict("key");
        assertEquals("v1", cache.get("key", () -> {
            assertNull(cache.putIfAbsent("key", "v2"));
            return "v1";
        }));
        assertEquals("v2", cache.getValue("key"));
        assertIdle();
    }

    @Test
    void nullValueIsLoadedOnce() {
        AtomicInteger calls = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            assertNull(cache.get("key", () -> {
                calls.incrementAndGet();
                return null;
            }));
        }
        assertEquals(1, calls.get());
    }

    private Future<String> startLoad(CountDownLatch release, Callable<String> loader) throws Exception {
        CountDownLatch loading = new CountDownLatch(1);
        Future<String> result = executor.submit(() -> cache.get("key", () -> {
            loading.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return loader.call();
        }));
        assertTrue(loading.await(5, TimeUnit.SECONDS));
        return result;
    }

    private Future<String> startWaiting(String value) {
        Future<String> result = executor.submit(() -> cache.get("key", () -> value));
        while (cache.syncLoads.get("key").getNumberOfDependents() == 0) Thread.onSpinWait();
        return result;
    }

    private void assertIdle() {
        assertTrue(cache.syncLoads.isEmpty());
        assertTrue(cache.loading.isEmpty());
    }
}
