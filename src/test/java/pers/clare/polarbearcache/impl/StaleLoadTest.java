package pers.clare.polarbearcache.impl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.cache.Cache;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import pers.clare.polarbearcache.PolarBearCacheEventService;
import pers.clare.polarbearcache.PolarBearCacheProperties;
import pers.clare.polarbearcache.proccessor.CacheAnnotationFactory;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A value read before an invalidation must not be cached after it.
 */
@Timeout(30)
class StaleLoadTest {
    private final EventService events = new EventService();
    private BasicCacheManager manager;
    private BasicCache cache;

    @BeforeEach
    void setUp() {
        manager = new BasicCacheManager(
                new CacheAnnotationFactory(), new PolarBearCacheProperties(), null, events);
        manager.afterPropertiesSet();
        cache = (BasicCache) manager.getCache("cache");
    }

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            complete(TransactionSynchronization.STATUS_ROLLED_BACK);
        }
        manager.destroy();
    }

    @Test
    void loadedValueIsCachedWithoutInvalidation() {
        Cache load = missedLoad();
        load.put("key", "v1");
        assertEquals("v1", cache.getValue("key"));
        assertEquals(1, cache.getStats().getPutCount());
        assertTrue(cache.loading.isEmpty());
    }

    @Test
    void invalidationRejectsPendingPut() {
        assertPendingPutRejected(() -> events.receive("cache\nkey"));
        assertPendingPutRejected(() -> events.receive("cache"));
        assertPendingPutRejected(() -> events.receive(""));
        assertPendingPutRejected(() -> cache.evict("key"));
        assertPendingPutRejected(() -> cache.clear());
        assertEquals(0, cache.getStats().getPutCount());
        assertEquals(5, cache.getStats().getRejectedLoadCount());
        assertEquals(0, cache.getStats().getLoadRetryCount());
    }

    @Test
    void recoveryRejectsPendingPut() {
        assertPendingPutRejected(() -> {
            events.version++;
            assertTrue(manager.isCacheable());
        });
        // The pending put itself triggers the recovery.
        assertPendingPutRejected(() -> events.version++);
        assertEquals(2, cache.getStats().getRejectedLoadCount());
        // The lookup was bypassed during the outage.
        events.available = false;
        Cache load = missedLoad();
        events.version++;
        events.available = true;
        load.put("key", "v1");
        assertNull(cache.get("key"));
    }

    @Test
    void directPutWinsOverPendingPut() {
        Cache load = missedLoad();
        cache.put("key", "v2");
        load.put("key", "v1");
        assertEquals("v2", cache.getValue("key"));
    }

    @Test
    void directPutSkippedDuringRecoveryStillRejectsPendingPut() {
        AtomicBoolean cacheable = new AtomicBoolean(true);
        BasicCacheManager recovering = new BasicCacheManager(
                new CacheAnnotationFactory(), new PolarBearCacheProperties(), null, null) {
            @Override
            public boolean isCacheable() {
                return cacheable.get();
            }
        };
        try {
            BasicCache target = (BasicCache) recovering.getCache("cache");
            Cache load = CacheInvocationView.forLoad(target);
            assertNull(load.get("key"));
            cacheable.set(false);
            target.put("key", "v2");
            cacheable.set(true);
            load.put("key", "v1");
            assertNull(target.get("key"));
        } finally {
            recovering.destroy();
        }
    }

    @Test
    void writeEvictsInsteadOfStoring() {
        cache.put("key", "v1");
        Cache write = CacheInvocationView.forWrite(cache);
        Cache load = missedLoad("other");
        write.put("key", "v2");
        write.put("other", "v2");
        load.put("other", "v1");
        assertNull(cache.get("key"));
        assertNull(cache.get("other"));
        manager.onEvict("cache", (key, old) -> "v3");
        write.put("key", "v2");
        assertEquals("v3", cache.getValue("key"));
    }

    @Test
    void unavailableCacheRemovesOldValueOnPut() {
        cache.put("key", "v1");
        events.available = false;
        cache.put("key", "v2");
        assertTrue(cache.store.isEmpty());
    }

    /**
     * An invalidation may run after a loader decides to store its value but before the value is visible.
     */
    @Test
    void invalidationWhileTheLoadedValueIsBeingStored() {
        List<Runnable> invalidations = List.of(
                () -> events.receive("slow\nkey"),
                () -> events.receive("slow"),
                () -> events.receive(""),
                () -> manager.getCache("slow").evict("key"),
                () -> manager.getCache("slow").clear());
        AtomicReference<Runnable> beforePublish = new AtomicReference<>();
        for (boolean handler : new boolean[]{false, true}) {
            if (handler) manager.onEvict("slow", (key, old) -> "v2");
            for (int i = 0; i < invalidations.size(); i++) {
                BasicCache slow = new BasicCache(manager, "slow", new ConcurrentHashMap<>() {
                    @Override
                    public Cache.ValueWrapper compute(String key, BiFunction<
                            ? super String, ? super Cache.ValueWrapper, ? extends Cache.ValueWrapper> function) {
                        Cache.ValueWrapper value = function.apply(key, get(key));
                        Runnable action = beforePublish.getAndSet(null);
                        if (action != null) action.run();
                        if (value == null) remove(key);
                        else put(key, value);
                        return value;
                    }
                }, 0, false);
                manager.cacheMap.put("slow", slow);
                Cache load = CacheInvocationView.forLoad(slow);
                assertNull(load.get("key"));
                beforePublish.set(invalidations.get(i));
                load.put("key", "v1");
                assertNotEquals("v1", slow.getValue("key"), "invalidation " + i + " handler " + handler);
                assertEquals(1, slow.getStats().getRejectedLoadCount(), "invalidation " + i + " handler " + handler);
            }
        }
    }

    /**
     * Without any invalidation, one of the loads must always leave its value.
     */
    @Test
    void concurrentLoadsAlwaysLeaveAValue() throws Exception {
        int threads = 4;
        int rounds = 20_000;
        AtomicInteger missing = new AtomicInteger();
        AtomicInteger round = new AtomicInteger();
        CyclicBarrier begin = new CyclicBarrier(threads);
        CyclicBarrier end = new CyclicBarrier(threads, () -> {
            if (cache.getValue("key" + round.getAndIncrement()) == null) missing.incrementAndGet();
        });
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> tasks = new java.util.ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(executor.submit(() -> {
                    for (int r = 0; r < rounds; r++) {
                        Cache load = CacheInvocationView.forLoad(cache);
                        String key = "key" + r;
                        begin.await(10, TimeUnit.SECONDS);
                        if (load.get(key) == null) load.put(key, "v1");
                        end.await(10, TimeUnit.SECONDS);
                    }
                    return null;
                }));
            }
            for (Future<?> task : tasks) task.get(25, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        assertEquals(0, missing.get());
    }

    /**
     * The table never shrinks, so clearing must not scan the marks of earlier loads that stored nothing.
     */
    @Test
    void clearDropsAbandonedMarksAtOnce() {
        for (int i = 0; i < 1_000; i++) CacheInvocationView.forLoad(cache).get("missing" + i);
        ConcurrentMap<?, ?> before = cache.loading;
        cache.clear();
        assertNotSame(before, cache.loading);
        assertTrue(cache.loading.isEmpty());
    }

    @Test
    void loadStartedAfterInvalidationIsCached() {
        Cache stale = missedLoad();
        cache.evict("key");
        Cache fresh = missedLoad();
        fresh.put("key", "v2");
        stale.put("key", "v1");
        assertEquals("v2", cache.getValue("key"));
    }

    @Test
    void transactionalPutIsRejectedWhenInvalidatedBeforeCommit() {
        TransactionSynchronizationManager.initSynchronization();
        Cache load = missedLoad();
        load.put("key", "v1");
        events.receive("cache\nkey");
        commit();
        assertNull(cache.get("key"));
        assertEquals(1, cache.getStats().getRejectedLoadCount());

        TransactionSynchronizationManager.initSynchronization();
        load = missedLoad();
        load.put("key", "v2");
        assertNull(cache.get("key"));
        commit();
        assertEquals("v2", cache.getValue("key"));
    }

    @Test
    void synchronizedLoadIsNotKeptAfterInvalidation() throws Exception {
        assertSynchronizedLoadRejected("cache\nkey");
        assertSynchronizedLoadRejected("cache");
        assertEquals(2, cache.getStats().getRejectedLoadCount());
        assertEquals(0, cache.getStats().getLoadRetryCount());
    }

    @Test
    void evictHandlerReplacesValueFromStaleSynchronizedLoad() throws Exception {
        manager.onEvict("cache", (key, old) -> "v2");
        synchronizedLoadDuring("cache\nkey");
        assertEquals("v2", cache.getValue("key"));
    }

    /**
     * A caller waiting for a load that is invalidated must load again, which counts as a retry.
     */
    @Test
    void waitingCallerRetriesInvalidatedLoad() throws Exception {
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> waiter = new AtomicReference<>();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = executor.submit(() -> cache.get("key", () -> {
                loading.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                return "v1";
            }));
            assertTrue(loading.await(5, TimeUnit.SECONDS));
            Future<String> second = executor.submit(() -> {
                waiter.set(Thread.currentThread());
                return cache.get("key", () -> "v2");
            });
            while (waiter.get() == null || waiter.get().getState() != Thread.State.WAITING) Thread.onSpinWait();
            events.receive("cache\nkey");
            release.countDown();
            assertEquals("v1", first.get(5, TimeUnit.SECONDS));
            assertEquals("v2", second.get(5, TimeUnit.SECONDS));
            assertEquals("v2", cache.getValue("key"));
            assertEquals(1, cache.getStats().getRejectedLoadCount());
            assertEquals(1, cache.getStats().getLoadRetryCount());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void reloadInvalidatedWhileBeingStoredIsRetried() {
        AtomicReference<Runnable> beforePublish = new AtomicReference<>();
        BasicCache slow = new BasicCache(manager, "slow", new ConcurrentHashMap<>() {
            @Override
            public Cache.ValueWrapper compute(String key, BiFunction<
                    ? super String, ? super Cache.ValueWrapper, ? extends Cache.ValueWrapper> function) {
                Cache.ValueWrapper value = function.apply(key, get(key));
                Runnable action = beforePublish.getAndSet(null);
                if (action != null) action.run();
                if (value == null) remove(key);
                else put(key, value);
                return value;
            }
        }, 0, false);
        manager.cacheMap.put("slow", slow);
        AtomicInteger calls = new AtomicInteger();
        manager.onEvict("slow", (key, old) -> "v" + calls.incrementAndGet());
        // The nested invalidation reloads too, so the retried value is the third one.
        beforePublish.set(() -> slow.onlyEvict("key"));
        slow.onlyEvict("key");
        assertEquals("v3", slow.getValue("key"));
        assertEquals(1, slow.getStats().getRejectedLoadCount());
        assertEquals(1, slow.getStats().getLoadRetryCount());
    }

    @Test
    void latestReloadWinsWhenInvalidatedAgain() {
        cache.put("key", "v1");
        AtomicInteger calls = new AtomicInteger();
        manager.onEvict("cache", (key, old) -> {
            if (calls.incrementAndGet() > 1) return "v3";
            cache.onlyEvict("key");
            return "v2";
        });
        cache.onlyEvict("key");
        assertEquals("v3", cache.getValue("key"));
        assertEquals(2, calls.get());
        assertTrue(cache.loading.isEmpty());
    }

    @Test
    void failedReloadLeavesNoMark() {
        cache.put("key", "v1");
        manager.onEvict("cache", (key, old) -> {
            throw new IllegalStateException("reload failed");
        });
        cache.onlyEvict("key");
        assertNull(cache.get("key"));
        assertTrue(cache.loading.isEmpty());
    }

    @Test
    void concurrentLoadsOfOneKeyKeepTheFirstResult() {
        Cache first = missedLoad();
        Cache second = missedLoad();
        second.put("key", "second");
        first.put("key", "first");
        assertEquals("second", cache.getValue("key"));
        assertEquals(1, cache.getStats().getPutCount());
        assertEquals(0, cache.getStats().getRejectedLoadCount());
        assertTrue(cache.loading.isEmpty());

        cache.evict("key");
        first = missedLoad();
        second = missedLoad();
        cache.evict("key");
        first.put("key", "v1");
        second.put("key", "v1");
        assertNull(cache.get("key"));
    }

    @Test
    void invalidatingAnotherKeyDoesNotRejectPendingPut() {
        for (int i = 0; i < 1_000; i++) {
            Cache load = missedLoad();
            cache.evict("other" + i);
            cache.put("another" + i, "value");
            events.receive("cache\nother");
            load.put("key", "v1");
            assertEquals("v1", cache.getValue("key"));
            cache.evict("key");
        }
    }

    @Test
    void abandonedMarksAreCollected() throws Exception {
        for (int i = 0; i < 1_000; i++) assertNull(CacheInvocationView.forLoad(cache).get("missing" + i));
        Cache load = missedLoad();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (cache.loading.size() > 1 && System.nanoTime() < deadline) {
            System.gc();
            Thread.sleep(10);
            // Any later load removes the collected marks.
            cache.startLoading("key");
        }
        assertEquals(1, cache.loading.size());
        // A load that is still running keeps its mark.
        load.put("key", "v1");
        assertEquals("v1", cache.getValue("key"));
    }

    /**
     * Readers load from a source while a writer updates it and then invalidates.
     */
    @Test
    void concurrentLoadsNeverLeaveStaleValue() throws Exception {
        for (String eviction : new String[]{"cache\nkey", "cache"}) {
            for (boolean sync : new boolean[]{false, true}) {
                ExecutorService executor = Executors.newFixedThreadPool(5);
                AtomicInteger source = new AtomicInteger();
                AtomicReference<String> stale = new AtomicReference<>();
                Phaser phaser = new Phaser(5);
                try {
                    CompletableFuture<?>[] tasks = new CompletableFuture[5];
                    for (int i = 0; i < 5; i++) {
                        boolean writer = i == 0;
                        tasks[i] = CompletableFuture.runAsync(() -> {
                            for (int round = 0; round < 5_000; round++) {
                                phaser.arriveAndAwaitAdvance();
                                if (writer) {
                                    source.incrementAndGet();
                                    events.receive(eviction);
                                } else if (sync) {
                                    cache.get("key", source::get);
                                } else {
                                    Cache load = CacheInvocationView.forLoad(cache);
                                    if (load.get("key") == null) load.put("key", source.get());
                                }
                                phaser.arriveAndAwaitAdvance();
                                if (writer) {
                                    Object value = cache.getValue("key");
                                    if (value != null && !value.equals(source.get())) {
                                        stale.compareAndSet(null, value + " != " + source.get());
                                    }
                                }
                            }
                        }, executor);
                    }
                    CompletableFuture.allOf(tasks).get(20, TimeUnit.SECONDS);
                } finally {
                    phaser.forceTermination();
                    executor.shutdownNow();
                }
                assertNull(stale.get(), eviction + " sync=" + sync);
                cache.onlyClear();
            }
        }
    }

    private void assertPendingPutRejected(Runnable invalidation) {
        Cache load = missedLoad();
        invalidation.run();
        load.put("key", "v1");
        assertNull(cache.get("key"));
    }

    private Cache missedLoad() {
        return missedLoad("key");
    }

    private Cache missedLoad(String key) {
        Cache load = CacheInvocationView.forLoad(cache);
        assertNull(load.get(key));
        return load;
    }

    private void assertSynchronizedLoadRejected(String event) throws Exception {
        synchronizedLoadDuring(event);
        assertNull(cache.get("key"));
    }

    private void synchronizedLoadDuring(String event) throws Exception {
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> loaded = executor.submit(() -> cache.get("key", () -> {
                loading.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                return "v1";
            }));
            assertTrue(loading.await(5, TimeUnit.SECONDS));
            Object mark = cache.loading.get("key");
            Future<?> invalidation = executor.submit(() -> events.receive(event));
            // Removing the entry may wait for the load, but the mark is removed first. A reload adds its own mark.
            while (cache.loading.get("key") == mark) Thread.onSpinWait();
            release.countDown();
            assertEquals("v1", loaded.get(5, TimeUnit.SECONDS));
            invalidation.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    private void commit() {
        List<TransactionSynchronization> synchronizations = TransactionSynchronizationManager.getSynchronizations();
        synchronizations.forEach(TransactionSynchronization::afterCommit);
        complete(TransactionSynchronization.STATUS_COMMITTED);
    }

    private void complete(int status) {
        List<TransactionSynchronization> synchronizations = TransactionSynchronizationManager.getSynchronizations();
        TransactionSynchronizationManager.clearSynchronization();
        synchronizations.forEach(each -> each.afterCompletion(status));
    }

    private static class EventService implements PolarBearCacheEventService {
        private volatile boolean available = true;
        private volatile long version;
        private Consumer<String> listener;

        void receive(String event) {
            listener.accept(event);
        }

        @Override
        public void send(String body) {
        }

        @Override
        public void addListener(Consumer<String> listener) {
            this.listener = listener;
        }

        @Override
        public boolean isAvailable() {
            return available;
        }

        @Override
        public long getInvalidationVersion() {
            return version;
        }
    }
}
