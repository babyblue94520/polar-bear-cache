package pers.clare.polarbearcache.impl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.cache.Cache;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.*;
import pers.clare.polarbearcache.PolarBearCache;
import pers.clare.polarbearcache.PolarBearCacheProperties;
import pers.clare.polarbearcache.proccessor.CacheAnnotationFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Invalidation must also hold in transaction callbacks and across dependent caches.
 */
class CacheInvalidationTest {
    private final CacheDependenciesImpl dependencies = new CacheDependenciesImpl();
    private final BasicCacheManager manager = new BasicCacheManager(
            new CacheAnnotationFactory(), new PolarBearCacheProperties(), dependencies, null);

    @AfterEach
    void tearDown() {
        manager.destroy();
    }

    @Test
    void invalidationsFromAfterCommitCallbackAreNotLost() {
        Cache cache = manager.getCache("cache");
        cache.put("key", "v1");
        afterCommit(() -> cache.evict("key"));
        assertNull(cache.get("key"));

        cache.put("key", "v1");
        afterCommit(cache::clear);
        assertNull(cache.get("key"));

        cache.put("key", "v1");
        afterCommit(manager::clear);
        assertNull(cache.get("key"));
    }

    @Test
    void evictionSurvivesAnotherFailingCallback() {
        Cache cache = manager.getCache("cache");
        cache.put("key", "v1");
        assertThrows(IllegalStateException.class, () -> transaction().executeWithoutResult(status -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    throw new IllegalStateException("callback failed");
                }
            });
            cache.evict("key");
        }));
        assertNull(cache.get("key"));
    }

    @Test
    void deferredActionRunsOnceAndNotAfterRollback() {
        Cache cache = manager.getCache("cache");
        List<String> cleared = new ArrayList<>();
        manager.onClear("cache", () -> cleared.add("cache"));
        cache.put("key", "v1");

        transaction().executeWithoutResult(status -> {
            cache.clear();
            status.setRollbackOnly();
        });
        assertNotNull(cache.get("key"));
        assertEquals(List.of(), cleared);

        transaction().executeWithoutResult(status -> cache.clear());
        assertNull(cache.get("key"));
        assertEquals(List.of("cache"), cleared);
    }

    @ParameterizedTest
    @CsvSource({"a,b", "b,a"})
    void clearAllDoesNotRebuildFromCacheNotClearedYet(String sourceName, String derivedName) {
        // Loads the derived value from the cached source each time any storage is cleared.
        Runnable load = () -> {
            Cache view = CacheInvocationView.forLoad(manager.getCache(derivedName));
            if (view.get("key") == null) {
                Object source = manager.getCacheOrNull(sourceName).getValue("key");
                view.put("key", source == null ? "v2" : source);
            }
        };
        for (String name : new String[]{sourceName, derivedName}) {
            BasicCache cache = new BasicCache(manager, name, new ConcurrentHashMap<>() {
                @Override
                public void clear() {
                    super.clear();
                    load.run();
                }
            }, 0, false);
            manager.cacheMap.put(name, cache);
            cache.put("key", "v1");
        }

        manager.onlyClear();

        assertNotEquals("v1", manager.getCacheOrNull(derivedName).getValue("key"));
        load.run();
        assertEquals("v2", manager.getCacheOrNull(derivedName).getValue("key"));
    }

    @Test
    void clearAllReloadsHandledCachesAndRunsEachClearHandlerOnce() {
        List<String> cleared = new ArrayList<>();
        for (String name : new String[]{"handled", "plain"}) {
            manager.getCache(name).put("key", "v1");
            manager.onClear(name, () -> {
                assertNotEquals("v1", manager.getCacheOrNull("handled").getValue("key"));
                assertNull(manager.getCacheOrNull("plain").getValue("key"));
                cleared.add(name);
            });
        }
        manager.onClear("missing", () -> cleared.add("missing"));
        manager.onEvict("handled", (key, old) -> "v2");

        manager.onlyClear();

        assertEquals("v2", manager.getCacheOrNull("handled").getValue("key"));
        cleared.sort(null);
        assertEquals(List.of("handled", "missing", "plain"), cleared);
    }

    @Test
    void dependentWithoutCounterpartIsSkipped() {
        dependencies.depend("lookup", Map.of("1", "one", "2", "two")::get, "source");
        manager.getCache("lookup").put("one", "v1");
        manager.getCache("lookup").put("two", "v1");
        manager.getCache("source").evict("3");
        assertNotNull(manager.getCache("lookup").get("one"));
        manager.getCache("source").evict("1");
        assertNull(manager.getCache("lookup").get("one"));
        assertNotNull(manager.getCache("lookup").get("two"));
    }

    /**
     * The child is rebuilt from the right branch right after the first eviction that reaches it.
     */
    @Test
    void sharedDependentIsInvalidatedAfterAllItsSources() {
        for (boolean clear : new boolean[]{false, true}) {
            for (String order : new String[]{"left,right", "right,left"}) {
                CacheDependenciesImpl diamond = new CacheDependenciesImpl();
                BasicCacheManager target = new BasicCacheManager(
                        new CacheAnnotationFactory(), new PolarBearCacheProperties(), diamond, null);
                for (String branch : order.split(",")) {
                    diamond.depend(branch, "source");
                    diamond.depend("child", branch);
                }
                diamond.depend("grandchild", "child");
                Runnable rebuild = () -> {
                    for (String branch : List.of("left", "right")) {
                        Object value = target.getCacheOrNull(branch).getValue("key");
                        Cache child = CacheInvocationView.forLoad(target.getCache("child"));
                        if (value != null && child.get("key") == null) child.put("key", value);
                    }
                };
                for (String name : List.of("source", "left", "right", "child", "grandchild")) {
                    BasicCache cache = new BasicCache(target, name, new ConcurrentHashMap<>() {
                        @Override
                        public Cache.ValueWrapper remove(Object key) {
                            Cache.ValueWrapper removed = super.remove(key);
                            rebuild.run();
                            return removed;
                        }

                        @Override
                        public void clear() {
                            super.clear();
                            rebuild.run();
                        }
                    }, 0, false);
                    target.cacheMap.put(name, cache);
                }
                for (String name : target.getCacheNames()) target.getCache(name).put("key", "v1");
                if (clear) target.clear("source");
                else target.evict("source", "key");
                for (String name : target.getCacheNames()) {
                    assertNull(target.getCache(name).get("key"), name + " " + order + " clear " + clear);
                }
                target.destroy();
            }
        }
    }

    @Test
    void cyclicDependenciesTerminate() {
        dependencies.depend("a", key -> key + "+", "b");
        dependencies.depend("b", key -> key + "+", "a");
        dependencies.depend("a", true, "c");
        dependencies.depend("c", true, "a");
        for (String name : new String[]{"a", "b", "c"}) manager.getCache(name).put("key+", "v1");
        manager.evict("a", "key");
        assertNull(manager.getCache("b").get("key+"));
        assertNull(manager.getCache("c").get("key+"));
        // Only the requested key of the source itself is evicted.
        assertNotNull(manager.getCache("a").get("key+"));
        assertDoesNotThrow(() -> manager.clear("b"));
    }

    @Test
    void failedKeyConversionClearsTheDependent() {
        dependencies.depend("converted", key -> String.valueOf(Integer.parseInt(key)), "source");
        dependencies.depend("grandchild", "converted");
        manager.getCache("converted").put("1", "v1");
        manager.getCache("grandchild").put("1", "v1");
        manager.getCache("source").evict("x");
        assertNull(manager.getCache("converted").get("1"));
        assertNull(manager.getCache("grandchild").get("1"));
    }

    /**
     * Reads during a full clear skip the caches, but must not delete what handlers have just reloaded.
     */
    @Test
    void readsDuringClearAllKeepReloadedValues() {
        manager.onEvict("handled", (key, old) -> "v2");
        manager.getCache("handled").put("key", "v1");
        List<Object> seen = new ArrayList<>();
        manager.cacheMap.put("plain", new BasicCache(manager, "plain", new ConcurrentHashMap<>() {
            @Override
            public void clear() {
                super.clear();
                Cache handled = manager.getCacheOrNull("handled");
                seen.add(handled.get("key"));
                seen.add(handled.get("key", () -> "loaded"));
                seen.add(handled.putIfAbsent("key", "absent"));
                handled.put("put", "v2");
            }
        }, 0, false));

        manager.onlyClear();

        assertEquals(java.util.Arrays.asList(null, "loaded", null), seen);
        assertEquals("v2", manager.getCacheOrNull("handled").getValue("key"));
        assertEquals("v2", manager.getCacheOrNull("handled").getValue("put"));
    }

    /**
     * Caches with a handler are reloaded first, so an ordinary load may still read another cache not cleared yet.
     */
    @Test
    void loadsIntoHandledCacheDuringClearAllAreNotKept() {
        for (boolean sync : new boolean[]{false, true}) {
            Cache source = manager.getCache("source");
            Cache handled = manager.getCache("handled");
            source.put("key", "v1");
            handled.put("other", "v1");
            manager.onEvict("handled", (key, old) -> {
                if (key.equals("other")) {
                    if (sync) {
                        handled.get("key", () -> source.get("key", String.class));
                    } else {
                        Cache load = CacheInvocationView.forLoad(handled);
                        assertNull(load.get("key"));
                        load.put("key", source.get("key", String.class));
                    }
                }
                return "v2";
            });

            manager.onlyClear();

            assertNull(handled.get("key"));
            assertEquals("v2", ((BasicCache) handled).getValue("other"));
            assertEquals("loaded", handled.get("key", () -> "loaded"));
            assertEquals("loaded", ((BasicCache) handled).getValue("key"));
            manager.getCache("handled").evict("key");
            manager.cacheMap.remove("handled");
        }
    }

    /**
     * Evicting while the whole cache is being reloaded must not lose an entry only a handler can restore.
     */
    @Test
    void clearDuringReloadKeepsTheHandlerResult() {
        AtomicInteger calls = new AtomicInteger();
        Cache cache = manager.getCache("handled");
        cache.put("key", "v0");
        manager.onEvict("handled", (key, old) -> {
            int call = calls.incrementAndGet();
            if (call == 1) cache.clear();
            return "v" + call;
        });
        cache.evict("key");
        assertEquals("v2", ((BasicCache) cache).getValue("key"));
    }

    @Test
    void unknownCommitResultEvictsButNeverStores() {
        Cache cache = manager.getCache("cache");
        cache.put("evicted", "v1");
        cache.put("written", "v1");
        cache.put("rolled back", "v1");
        TransactionTemplate unknown = new TransactionTemplate(new TestTransactionManager() {
            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                throw new TransactionSystemException("connection lost");
            }
        });
        assertThrows(TransactionSystemException.class, () -> unknown.executeWithoutResult(status -> {
            cache.evict("evicted");
            cache.put("written", "v2");
            Cache load = CacheInvocationView.forLoad(cache);
            assertNull(load.get("loaded"));
            load.put("loaded", "v2");
        }));
        for (String key : List.of("evicted", "written", "loaded")) assertNull(cache.get(key), key);
        assertNotNull(cache.get("rolled back"));
    }

    /**
     * Without an actual transaction, Spring still reports a rollback on failure, but earlier writes are permanent.
     */
    @Test
    void failureOutsideAnActualTransactionStillEvicts() {
        Cache cache = manager.getCache("cache");
        TransactionTemplate transaction = transaction();
        for (int propagation : new int[]{
                TransactionDefinition.PROPAGATION_SUPPORTS, TransactionDefinition.PROPAGATION_NOT_SUPPORTED}) {
            transaction.setPropagationBehavior(propagation);
            cache.put("evicted", "v1");
            cache.put("written", "v1");
            assertThrows(IllegalStateException.class, () -> transaction.executeWithoutResult(status -> {
                cache.evict("evicted");
                cache.put("written", "v2");
                throw new IllegalStateException("failed later");
            }));
            assertNull(cache.get("evicted"));
            assertNull(cache.get("written"));
        }
    }

    /**
     * Until the commit, a load can still read the old value of a source evicted by its own transaction.
     */
    @Test
    void loadAfterEvictionInTheSameTransactionIsNotKept() {
        dependencies.depend("derived", "source");
        Cache source = manager.getCache("source");
        source.put("key", "v1");
        transaction().executeWithoutResult(status -> {
            source.evict("key");
            Cache load = CacheInvocationView.forLoad(manager.getCache("derived"));
            assertNull(load.get("key"));
            load.put("key", source.get("key", String.class));
        });
        assertNull(manager.getCache("derived").get("key"));
    }

    @Test
    void failingCustomCacheDoesNotStopTheOthers() {
        PolarBearCache broken = mock(PolarBearCache.class);
        doThrow(new IllegalStateException("broken")).when(broken).onlyClear();
        doThrow(new IllegalStateException("broken")).when(broken).onlyEvict("key");
        for (int i = 0; i < 8; i++) {
            String name = "cache" + i;
            dependencies.depend(name, "source");
            if (i % 2 == 0) manager.cacheMap.put(name, broken);
            else manager.getCache(name).put("key", "v1");
        }
        manager.evict("source", "key");
        for (int i = 1; i < 8; i += 2) {
            assertNull(manager.getCache("cache" + i).get("key"));
            manager.getCache("cache" + i).put("key", "v1");
        }
        manager.onlyClear();
        for (int i = 1; i < 8; i += 2) assertNull(manager.getCache("cache" + i).get("key"));
    }

    /**
     * Earlier versions evicted every key matching such a key.
     */
    @Test
    void keyStartingWithRegexIsAnOrdinaryKey() {
        dependencies.depend("same", "source");
        for (String name : new String[]{"source", "same"}) {
            manager.getCache(name).put("regex:.", "v1");
            manager.getCache(name).put("other", "v1");
        }
        manager.getCache("source").evict("regex:.");
        for (String name : new String[]{"source", "same"}) {
            assertNull(manager.getCache(name).get("regex:."));
            assertNotNull(manager.getCache(name).get("other"));
            manager.getCache(name).put("regex:[", "v1");
        }
        manager.receive("source\nregex:[");
        assertNull(manager.getCache("source").get("regex:["));
        assertNotNull(manager.getCache("source").get("other"));
    }

    @Test
    void singleKeyStillEvictsOnlyTheConvertedKey() {
        dependencies.depend("converted", key -> "user:" + key, "source");
        manager.getCache("converted").put("user:1", "v1");
        manager.getCache("converted").put("user:2", "v1");
        manager.getCache("source").evict("1");
        assertNull(manager.getCache("converted").get("user:1"));
        assertNotNull(manager.getCache("converted").get("user:2"));
    }

    @Test
    void clearHandlersRunAfterAllDependentsAreCleared() {
        dependencies.depend("child", true, "parent");
        dependencies.depend("grandchild", true, "child");
        String[] names = {"parent", "child", "grandchild"};
        List<String> cleared = new ArrayList<>();
        List<String> stale = new ArrayList<>();
        for (String name : names) {
            manager.onClear(name, () -> {
                cleared.add(name);
                for (String other : names) {
                    if (manager.getCacheOrNull(other).getValue("key") != null) stale.add(name + " saw " + other);
                }
            });
        }
        assertHandlersRunOnce(names, cleared, stale, () -> manager.getCache("parent").clear(), 3);
        assertHandlersRunOnce(names, cleared, stale, () -> manager.onlyClear("parent"), 3);
        // Evicting one key clears the dependents entirely, but not the parent itself.
        assertHandlersRunOnce(names, cleared, stale, () -> manager.getCache("parent").evict("key"), 2);
    }

    private void assertHandlersRunOnce(
            String[] names, List<String> cleared, List<String> stale, Runnable invalidation, int expected
    ) {
        for (String name : names) manager.getCache(name).put("key", "v1");
        cleared.clear();
        invalidation.run();
        assertEquals(List.of(), stale);
        assertEquals(expected, cleared.size(), cleared.toString());
        assertEquals(expected, cleared.stream().distinct().count(), cleared.toString());
    }

    private static void afterCommit(Runnable action) {
        transaction().executeWithoutResult(status ->
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        action.run();
                    }
                }));
    }

    private static TransactionTemplate transaction() {
        return new TransactionTemplate(new TestTransactionManager());
    }

    private static class TestTransactionManager extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }
}
