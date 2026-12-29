package pers.clare.polarbearcache.impl;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import pers.clare.polarbearcache.PolarBearCache;
import pers.clare.polarbearcache.metrics.CacheMetricsCollector;
import pers.clare.polarbearcache.metrics.CacheStats;
import pers.clare.polarbearcache.proccessor.CacheAliveConfig;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;


public class BasicCache implements PolarBearCache {
    private static final Logger log = LoggerFactory.getLogger(BasicCache.class);

    // Keys being loaded. An invalidation removes the mark, so the loader knows its value is outdated.
    // Clearing replaces the whole map, which rejects every load in progress at once.
    volatile ConcurrentMap<String, LoadMark.Ref> loading = new ConcurrentHashMap<>();
    private final ReferenceQueue<LoadMark> abandonedLoads = new ReferenceQueue<>();

    // Synchronized loads in progress. They run outside the storage, so loaders may use any cache.
    final ConcurrentMap<String, SyncLoad> syncLoads = new ConcurrentHashMap<>();

    protected volatile ConcurrentMap<String, Cache.ValueWrapper> store;
    protected final BasicCacheManager manager;
    protected final String name;
    protected volatile long effectiveTime;
    protected volatile boolean extension;
    protected final CacheMetricsCollector metrics;

    protected BasicCache(
            BasicCacheManager manager
            , String name
            , long effectiveTime
            , boolean extension
    ) {
        this(manager, name, new ConcurrentHashMap<>(), effectiveTime, extension);
    }

    protected BasicCache(
            BasicCacheManager manager
            , String name
            , ConcurrentMap<String, Cache.ValueWrapper> store
            , long effectiveTime
            , boolean extension
    ) {
        this.store = store;
        this.name = name;
        this.manager = manager;
        this.effectiveTime = effectiveTime;
        this.extension = extension;
        this.metrics = new CacheMetricsCollector(name);
    }

    /**
     * Applies settings found after this cache was created. Entries stored without a TTL expire on the next read.
     */
    void applyAlive(CacheAliveConfig config) {
        extension = config.isExtension();
        effectiveTime = config.getEffectiveTime();
    }

    @Override
    public CacheStats getStats() {
        return metrics.toSnapshot();
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public Object getNativeCache() {
        return Collections.unmodifiableMap(store);
    }

    /**
     * Marks a key before an ordinary load. Returns {@code null} if the value must not be cached: while all caches
     * are being cleared, a cache with an onEvict handler is done first, so a load could still read another old cache.
     */
    LoadMark startLoading(String key) {
        // Mark before checking, so a clear starting in between rejects the mark.
        LoadMark mark = markLoading(key);
        return manager.isClearingAll() && manager.getEvictHandler(name) != null ? null : mark;
    }

    /**
     * Concurrent loads of a key share one mark: the first to finish stores its value,
     * and the others leave that value in place.
     */
    private LoadMark markLoading(String key) {
        // Loads that fail or skip caching never remove their mark.
        for (Reference<?> ref; (ref = abandonedLoads.poll()) != null; ) ((LoadMark.Ref) ref).unregister();
        ConcurrentMap<String, LoadMark.Ref> marks = loading;
        AtomicReference<LoadMark> result = new AtomicReference<>();
        marks.compute(key, (k, ref) -> {
            LoadMark mark = ref == null ? null : ref.get();
            if (mark == null) mark = new LoadMark(k, marks, abandonedLoads);
            result.set(mark);
            return mark.ref;
        });
        return result.get();
    }

    /**
     * Rejects the loads of a key. Always call before changing the storage: a loader stores first and checks its mark
     * afterwards, so either it sees the rejection or its value is already there to be removed.
     */
    private void rejectLoads(String key) {
        LoadMark.Ref ref = loading.remove(key);
        if (ref != null) ref.rejected = true;
    }

    private void rejectLoads() {
        loading = new ConcurrentHashMap<>();
    }

    private boolean isRejected(LoadMark mark) {
        return mark.ref.rejected || loading != mark.ref.marks;
    }

    /**
     * A mark is also gone once another load of the key has finished.
     */
    private boolean isLoading(LoadMark mark) {
        return !isRejected(mark) && mark.ref.marks.get(mark.ref.key) == mark.ref;
    }

    /**
     * Call after storing. Removes the stored value if the key was invalidated meanwhile.
     */
    private boolean finishLoading(
            ConcurrentMap<String, Cache.ValueWrapper> targetStore, Cache.ValueWrapper stored, LoadMark mark
    ) {
        mark.ref.unregister();
        if (!isRejected(mark)) return true;
        targetStore.remove(mark.ref.key, stored);
        metrics.recordRejectedLoad();
        return false;
    }

    /**
     * Held by the loader only, so the entry of an abandoned load can be collected.
     */
    protected static final class LoadMark {
        private final Ref ref;

        private LoadMark(String key, ConcurrentMap<String, Ref> marks, ReferenceQueue<LoadMark> queue) {
            ref = new Ref(key, marks, this, queue);
        }

        static final class Ref extends WeakReference<LoadMark> {
            private final String key;
            private final ConcurrentMap<String, Ref> marks;
            private volatile boolean rejected;

            private Ref(String key, ConcurrentMap<String, Ref> marks, LoadMark mark, ReferenceQueue<LoadMark> queue) {
                super(mark, queue);
                this.key = key;
                this.marks = marks;
            }

            private void unregister() {
                marks.remove(key, this);
            }
        }
    }

    void discardStorage() {
        rejectLoads();
        store = new ConcurrentHashMap<>();
        metrics.recordRecoveryClear();
    }

    @Override
    public Object getValue(String key) {
        Cache.ValueWrapper value = get(key);
        if (value == null) return null;
        return value.get();
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Object key, Class<T> type) {
        return (T) getValue(String.valueOf(key));
    }

    /**
     * Loads once per key and caches immediately, including inside a transaction. Concurrent callers wait for
     * the value and load again if it was invalidated or failed.
     * Callers must avoid caching uncommitted data; rollback does not undo this load.
     */
    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Object key, Callable<T> valueLoader) {
        String strKey = String.valueOf(key);
        SyncLoad load = null;
        boolean waited = false;
        while (true) {
            if (!isReadable(strKey)) {
                metrics.recordBypass();
                return loadValue(key, valueLoader);
            }
            BasicCacheValueWrapper cached = getValidValue(strKey, true);
            if (cached != null) {
                metrics.recordHit();
                return (T) cached.get();
            }
            if (load == null) load = new SyncLoad();
            SyncLoad running = syncLoads.putIfAbsent(strKey, load);
            if (running == null) break;
            if (running.owner == load.owner) {
                // The loader requested its own key. The outer load stores the value.
                metrics.recordMiss();
                return loadValue(key, valueLoader);
            }
            running.join();
            waited = true;
        }
        try {
            return loadSynchronized(key, strKey, valueLoader, waited);
        } finally {
            syncLoads.remove(strKey, load);
            load.complete(null);
        }
    }

    @SuppressWarnings("unchecked")
    private <T> T loadSynchronized(Object key, String strKey, Callable<T> valueLoader, boolean retry) {
        // The previous load may have finished just before this one was registered.
        BasicCacheValueWrapper cached = getValidValue(strKey, true);
        if (cached != null) {
            metrics.recordHit();
            return (T) cached.get();
        }
        metrics.recordMiss();
        if (retry) metrics.recordLoadRetry();
        ConcurrentMap<String, Cache.ValueWrapper> targetStore = store;
        LoadMark mark = startLoading(strKey);
        T value = loadValue(key, valueLoader);
        if (mark == null) metrics.recordRejectedLoad();
        else storeLoaded(targetStore, strKey, createValueWrapper(value), mark);
        return value;
    }

    static final class SyncLoad extends CompletableFuture<Void> {
        private final Thread owner = Thread.currentThread();
    }

    @Override
    public Cache.ValueWrapper get(Object key) {
        String strKey = String.valueOf(key);
        if (!isReadable(strKey)) {
            metrics.recordBypass();
            return null;
        }
        BasicCacheValueWrapper val = getValidValue(strKey);
        if (val != null) {
            metrics.recordHit();
        } else {
            metrics.recordMiss();
        }
        return val;
    }

    private boolean isReadable(String key) {
        // Only skip the storage. Its entry may be current, such as one just stored by an onEvict handler.
        if (manager.isBypassed()) return false;
        if (manager.isCacheable()) return true;
        store.remove(key);
        return false;
    }

    private BasicCacheValueWrapper getValidValue(String key) {
        return getValidValue(key, false);
    }

    /**
     * A synchronized load keeps an expired entry until its replacement is stored.
     */
    private BasicCacheValueWrapper getValidValue(String key, boolean keepExpired) {
        AtomicReference<BasicCacheValueWrapper> result = new AtomicReference<>();
        store.computeIfPresent(key, (k, current) -> {
            BasicCacheValueWrapper value = getValidValue(current);
            result.set(value);
            if (value != null || keepExpired) return current;
            recordExpiredValue(current);
            return null;
        });
        return result.get();
    }

    private BasicCacheValueWrapper getValidValue(Cache.ValueWrapper current) {
        if (!(current instanceof BasicCacheValueWrapper)) return null;
        BasicCacheValueWrapper value = (BasicCacheValueWrapper) current;
        long effectiveTime = this.effectiveTime;
        if (effectiveTime == 0) return value;

        long now = System.currentTimeMillis();
        if (value.getValidTime() <= now) return null;
        if (extension) value.setValidTime(now + effectiveTime);
        return value;
    }

    private void recordExpiredValue(Cache.ValueWrapper rejectedValue) {
        if (rejectedValue instanceof BasicCacheValueWrapper) metrics.recordExpiration();
    }

    private <T> T loadValue(Object key, Callable<T> valueLoader) {
        try {
            return valueLoader.call();
        } catch (Exception e) {
            throw new ValueRetrievalException(key, valueLoader, e);
        }
    }

    /**
     * Stores a value the caller knows to be current. Loads in progress may hold older data and are rejected.
     */
    @Override
    public void put(Object key, Object value) {
        String strKey = String.valueOf(key);
        rejectLoads(strKey);
        if (!manager.isCacheable()) {
            store.remove(strKey);
            return;
        }
        store.put(strKey, createValueWrapper(value));
        metrics.recordPut();
    }

    /**
     * Stores a loaded value only if the key has not been invalidated since it was marked.
     * No mark means the load started while all caches were being cleared.
     * {@code @Cacheable} writes through this method instead of {@link #put(Object, Object)}.
     */
    protected void putLoaded(Object key, Object value, LoadMark mark) {
        if (mark == null) {
            metrics.recordRejectedLoad();
            return;
        }
        String strKey = String.valueOf(key);
        // Recovery may run here and remove the mark.
        if (!manager.isCacheable()) {
            if (isRejected(mark)) metrics.recordRejectedLoad();
            return;
        }
        ConcurrentMap<String, Cache.ValueWrapper> targetStore = store;
        if (storeLoaded(targetStore, strKey, createValueWrapper(value), mark)) metrics.recordPut();
    }

    private boolean storeLoaded(
            ConcurrentMap<String, Cache.ValueWrapper> targetStore, String key,
            Cache.ValueWrapper replacement, LoadMark mark
    ) {
        Cache.ValueWrapper stored = targetStore.compute(key, (k, current) -> {
            if (!isLoading(mark) || getValidValue(current) != null) return current;
            recordExpiredValue(current);
            return replacement;
        });
        if (stored == replacement) return finishLoading(targetStore, replacement, mark);
        mark.ref.unregister();
        if (isRejected(mark)) metrics.recordRejectedLoad();
        return false;
    }

    @Override
    public Cache.ValueWrapper putIfAbsent(Object key, Object value) {
        String strKey = String.valueOf(key);
        if (!isReadable(strKey)) return null;

        BasicCacheValueWrapper current = getValidValue(strKey);
        if (current != null) return current;

        AtomicReference<Cache.ValueWrapper> existing = new AtomicReference<>();
        ConcurrentMap<String, Cache.ValueWrapper> targetStore = store;
        targetStore.compute(strKey, (k, wrapper) -> {
            BasicCacheValueWrapper valid = getValidValue(wrapper);
            if (valid != null) {
                existing.set(valid);
                return valid;
            }
            Cache.ValueWrapper replacement = createValueWrapper(value);
            recordExpiredValue(wrapper);
            return replacement;
        });
        Cache.ValueWrapper prev = existing.get();
        if (prev == null) {
            metrics.recordPut();
        }
        return prev;
    }


    protected Cache.ValueWrapper createValueWrapper(Object value) {
        return new BasicCacheValueWrapper(value, System.currentTimeMillis() + effectiveTime);
    }

    @Override
    public void putNotify(String key) {
        if (key == null) return;
        manager.evictDependents(name, key);
        manager.evictNotify(name, key);
    }

    @Override
    public void expire(long now) {
        if (effectiveTime == 0) return;
        ConcurrentMap<String, Cache.ValueWrapper> targetStore = store;
        if (targetStore.isEmpty()) return;
        long oldSize = targetStore.size();
        long t = System.currentTimeMillis();
        targetStore.forEach((key, ignored) -> targetStore.computeIfPresent(key, (k, current) -> {
            if (!(current instanceof BasicCacheValueWrapper)) return null;
            if (((BasicCacheValueWrapper) current).getValidTime() > now) return current;
            metrics.recordExpiration();
            return null;
        }));
        log.debug("{} > {} expire {}ms", oldSize, targetStore.size(), System.currentTimeMillis() - t);
    }

    @Override
    public void evict(Object key) {
        String str = String.valueOf(key);
        doEvict(str);
        manager.evictDependents(name, str);
        evictNotify(str);
    }

    public void onlyEvict(String key) {
        if (key == null) return;
        doEvict(key);
    }

    public void evictNotify(String key) {
        manager.evictNotify(name, key);
    }

    private void doEvict(String key) {
        log.debug("doEvict name:{} key:{}", name, key);
        ConcurrentMap<String, Cache.ValueWrapper> targetStore = store;
        rejectLoads(key);
        if (remove(targetStore, key)) metrics.recordKeyEvict();
    }

    private boolean remove(ConcurrentMap<String, Cache.ValueWrapper> targetStore, String key) {
        BiFunction<String, Object, Object> evictHandler = manager.getEvictHandler(name);
        if (evictHandler == null) {
            return targetStore.remove(key) != null;
        }
        return reload(targetStore, key, targetStore.get(key), evictHandler);
    }

    private boolean reload(
            ConcurrentMap<String, Cache.ValueWrapper> targetStore, String key,
            Cache.ValueWrapper expected, BiFunction<String, Object, Object> handler
    ) {
        LoadMark mark = markLoading(key);
        Cache.ValueWrapper replacement = reloadValue(key, expected == null ? null : expected.get(), handler);
        if (replacement == null) {
            mark.ref.unregister();
            return expected != null && targetStore.remove(key, expected);
        }
        Cache.ValueWrapper stored = targetStore.compute(key, (k, current) -> {
            // Keep a newer entry, and leave the old one to the later invalidation that rejected this result.
            if (current != null && current != expected || isRejected(mark)) return current;
            return isLoading(mark) ? replacement : null;
        });
        if (stored != replacement) {
            if (isRejected(mark)) metrics.recordRejectedLoad();
        } else if (!finishLoading(targetStore, replacement, mark)) {
            // Invalidated right after storing. The entry was removed, so the later invalidation may not have seen it.
            metrics.recordLoadRetry();
            return reload(targetStore, key, expected, handler);
        }
        return false;
    }

    private Cache.ValueWrapper reloadValue(
            String key, Object oldValue, BiFunction<String, Object, Object> handler
    ) {
        try {
            Object value = handler.apply(key, oldValue);
            return value == null ? null : createValueWrapper(value);
        } catch (Exception e) {
            log.warn("Cache reload failed, invalidating {} key:{}", name, key, e);
            return null;
        }
    }

    @Override
    public void clear() {
        clearStorage();
        manager.clearDependents(name);
        manager.dispatchClear(name);
        manager.clearNotify(name);
    }

    public void onlyClear() {
        clearStorage();
        manager.dispatchClear(name);
    }

    /**
     * Clears without calling onClear handlers. The manager calls them once dependent caches are cleared too.
     */
    protected void clearStorage() {
        ConcurrentMap<String, Cache.ValueWrapper> targetStore = store;
        BiFunction<String, Object, Object> evictHandler = manager.getEvictHandler(name);
        rejectLoads();
        if (evictHandler == null) {
            targetStore.clear();
        } else {
            targetStore.forEach((key, expected) -> reload(targetStore, key, expected, evictHandler));
        }
        metrics.recordClear();
        log.debug("clear name:{}", name);
    }

}
