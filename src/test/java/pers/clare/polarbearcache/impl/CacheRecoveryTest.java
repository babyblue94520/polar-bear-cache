package pers.clare.polarbearcache.impl;

import org.junit.jupiter.api.Test;
import pers.clare.polarbearcache.PolarBearCache;
import pers.clare.polarbearcache.PolarBearCacheEventService;
import pers.clare.polarbearcache.PolarBearCacheProperties;
import pers.clare.polarbearcache.metrics.CacheAvailability;
import pers.clare.polarbearcache.metrics.CacheMetricsProvider;
import pers.clare.polarbearcache.proccessor.CacheAnnotationFactory;

import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CacheRecoveryTest {
    @Test
    void concurrentRequestsBypassCacheUntilRecoveryFinishes() throws Exception {
        verifyConcurrentRecovery(false);
    }

    @Test
    void outageDuringRecoveryRequiresAnotherRecovery() throws Exception {
        verifyConcurrentRecovery(true);
    }

    @Test
    void failingCustomCacheKeepsCachesBypassedUntilItIsCleared() {
        PolarBearCacheEventService service = mock(PolarBearCacheEventService.class);
        when(service.isAvailable()).thenReturn(true);
        BasicCacheManager manager = new BasicCacheManager(
                new CacheAnnotationFactory(), new PolarBearCacheProperties(), null, service);
        try {
            PolarBearCache custom = mock(PolarBearCache.class);
            doThrow(new IllegalStateException("broken")).doNothing().when(custom).onlyClear();
            manager.cacheMap.put("custom", custom);
            manager.getCache("cache").put("key", "old");
            when(service.getInvalidationVersion()).thenReturn(1L);
            assertNull(manager.getCache("cache").get("key"));
            assertNotEquals(CacheAvailability.AVAILABLE, manager.getMetricsProvider().getAvailability());
            assertTrue(manager.isCacheable());
            assertNull(manager.getCache("cache").get("key"));
        } finally {
            manager.destroy();
        }
    }

    private void verifyConcurrentRecovery(boolean interruptRecovery) throws Exception {
        PolarBearCacheEventService service = mock(PolarBearCacheEventService.class);
        when(service.isAvailable()).thenReturn(true);
        BasicCacheManager manager = new BasicCacheManager(
                new CacheAnnotationFactory(), new PolarBearCacheProperties(), null, service);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        BasicCache cache = new BasicCache(manager, "cache", 0, false) {
            @Override
            void discardStorage() {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("Recovery blocked");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                super.discardStorage();
            }
        };
        manager.cacheMap.put("cache", cache);
        CacheMetricsProvider metrics = manager.getMetricsProvider();
        try {
            assertEquals(CacheAvailability.AVAILABLE, metrics.getAvailability());
            cache.put("key", "old");
            when(service.getInvalidationVersion()).thenReturn(1L);
            assertEquals(CacheAvailability.RECOVERY_REQUIRED, metrics.getAvailability());
            assertEquals(0, metrics.getStats("cache").getRecoveryClearCount());
            Future<Boolean> recovery = executor.submit(manager::isCacheable);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals(CacheAvailability.RECOVERING, metrics.getAvailability());
            assertFalse(executor.submit(manager::isCacheable).get(2, TimeUnit.SECONDS));
            if (interruptRecovery) {
                when(service.isAvailable()).thenReturn(false);
                when(service.getInvalidationVersion()).thenReturn(2L);
                assertEquals(CacheAvailability.EVENT_SERVICE_UNAVAILABLE, metrics.getAvailability());
                assertFalse(manager.isCacheable());
                when(service.isAvailable()).thenReturn(true);
                assertFalse(executor.submit(manager::isCacheable).get(2, TimeUnit.SECONDS));
            }
            release.countDown();
            assertEquals(!interruptRecovery, recovery.get(5, TimeUnit.SECONDS));
            assertTrue(manager.isCacheable());
            assertEquals(CacheAvailability.AVAILABLE, metrics.getAvailability());
            assertEquals(interruptRecovery ? 2 : 1, metrics.getStats("cache").getRecoveryClearCount());
            assertEquals(0, metrics.getStats("cache").getClearCount());
            assertNull(cache.get("key"));
        } finally {
            release.countDown();
            executor.shutdownNow();
            manager.destroy();
        }
    }

    @Test
    void countsReadsThatBypassUnavailableEventService() {
        PolarBearCacheEventService service = mock(PolarBearCacheEventService.class);
        BasicCacheManager manager = new BasicCacheManager(
                new CacheAnnotationFactory(), new PolarBearCacheProperties(), null, service);
        try {
            PolarBearCache cache = (PolarBearCache) manager.getCache("cache");
            assertEquals(CacheAvailability.EVENT_SERVICE_UNAVAILABLE, manager.getMetricsProvider().getAvailability());
            assertNull(cache.get("key"));
            assertEquals("loaded", cache.get("key", () -> "loaded"));
            assertEquals(2, cache.getStats().getBypassCount());
            assertEquals(2, cache.getStats().getMissCount());
            assertEquals(0, cache.getStats().getExpiredCount());
        } finally {
            manager.destroy();
        }
    }

    @Test
    void transactionWritesToCurrentStorageAfterRecovery() {
        PolarBearCacheEventService service = mock(PolarBearCacheEventService.class);
        when(service.isAvailable()).thenReturn(true);
        BasicCacheManager manager = new BasicCacheManager(
                new CacheAnnotationFactory(), new PolarBearCacheProperties(), null, service);
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            PolarBearCache cache = (PolarBearCache) manager.getCache("cache");
            cache.put("put", "committed");
            cache.putIfAbsent("absent", "stale");
            when(service.getInvalidationVersion()).thenReturn(1L);
            assertNull(cache.get("put"));
            org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()
                    .forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
            assertEquals("committed", cache.getValue("put"));
            assertNull(cache.get("absent"));
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
            manager.destroy();
        }
    }

    @Test
    void recoveryDiscardsUnreadEntriesWithoutPublishingOrReloading() {
        PolarBearCacheEventService service = mock(PolarBearCacheEventService.class);
        when(service.isAvailable()).thenReturn(true);
        BasicCacheManager manager = new BasicCacheManager(
                new CacheAnnotationFactory(), new PolarBearCacheProperties(), null, service);
        try {
            PolarBearCache first = (PolarBearCache) manager.getCache("first");
            PolarBearCache unread = (PolarBearCache) manager.getCache("unread");
            first.put("key", "old");
            unread.put("key", "old");
            manager.onEvict("unread", (key, value) -> "reloaded");
            // The entire outage occurs without any cache request.
            when(service.getInvalidationVersion()).thenReturn(1L);
            assertNull(first.get("key"));
            assertNull(unread.get("key"));
            verify(service, never()).send(anyString());
        } finally {
            manager.destroy();
        }
    }
}
