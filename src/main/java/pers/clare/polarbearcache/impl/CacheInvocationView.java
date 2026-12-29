package pers.clare.polarbearcache.impl;

import org.springframework.cache.Cache;
import pers.clare.polarbearcache.PolarBearCache;
import pers.clare.polarbearcache.metrics.CacheStats;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * A cache view for one annotated invocation, linking what happens before the method runs to the later put.
 * {@code @Cacheable} marks the key as loading on a miss, so its put is rejected if the key was invalidated meanwhile.
 * {@code @CachePut} never stores its value in a {@link BasicCache}: its put evicts the key and notifies other
 * instances. The order of concurrent writes is unknown, so only a later load can tell which value is current.
 * Never share an instance between invocations.
 */
public final class CacheInvocationView implements PolarBearCache {
    private final PolarBearCache target;
    // Null for @CachePut.
    private final BasicCache loadTarget;
    private volatile BasicCache.LoadMark loadMark;

    private CacheInvocationView(PolarBearCache target, BasicCache loadTarget) {
        this.target = target;
        this.loadTarget = loadTarget;
    }

    /**
     * Returns a view for {@code @Cacheable}, or the cache itself when it does not support marks.
     */
    public static Cache forLoad(Cache cache) {
        return cache instanceof BasicCache ? new CacheInvocationView((BasicCache) cache, (BasicCache) cache) : cache;
    }

    /**
     * Returns a view for {@code @CachePut}, or the cache itself when it cannot notify other instances.
     */
    public static Cache forWrite(Cache cache) {
        return cache instanceof PolarBearCache ? new CacheInvocationView((PolarBearCache) cache, null) : cache;
    }

    @Override
    public Cache.ValueWrapper get(Object key) {
        Cache.ValueWrapper value = target.get(key);
        // The caller starts loading after this returns.
        if (value == null) startLoading(key);
        return value;
    }

    private void startLoading(Object key) {
        if (loadTarget != null) loadMark = loadTarget.startLoading(String.valueOf(key));
    }

    @Override
    public void put(Object key, Object value) {
        if (loadTarget != null) {
            loadTarget.putLoaded(key, value, loadMark);
        } else if (target instanceof BasicCache) {
            target.evict(key);
        } else {
            // Custom caches decide what to store.
            target.put(key, value);
            target.putNotify(String.valueOf(key));
        }
    }

    @Override
    public CompletableFuture<?> retrieve(Object key) {
        // The result arrives later, so mark the key up front.
        startLoading(key);
        return target.retrieve(key);
    }

    @Override
    public <T> CompletableFuture<T> retrieve(Object key, Supplier<CompletableFuture<T>> valueLoader) {
        return target.retrieve(key, valueLoader);
    }

    @Override
    public String getName() {
        return target.getName();
    }

    @Override
    public Object getNativeCache() {
        return target.getNativeCache();
    }

    @Override
    public Object getValue(String key) {
        return target.getValue(key);
    }

    @Override
    public <T> T get(Object key, Class<T> type) {
        return target.get(key, type);
    }

    @Override
    public <T> T get(Object key, Callable<T> valueLoader) {
        return target.get(key, valueLoader);
    }

    @Override
    public Cache.ValueWrapper putIfAbsent(Object key, Object value) {
        return target.putIfAbsent(key, value);
    }

    @Override
    public void putNotify(String key) {
        target.putNotify(key);
    }

    @Override
    public void evict(Object key) {
        target.evict(key);
    }

    @Override
    public boolean evictIfPresent(Object key) {
        return target.evictIfPresent(key);
    }

    @Override
    public void onlyEvict(String key) {
        target.onlyEvict(key);
    }

    @Override
    public void clear() {
        target.clear();
    }

    @Override
    public boolean invalidate() {
        return target.invalidate();
    }

    @Override
    public void onlyClear() {
        target.onlyClear();
    }

    @Override
    public void expire(long now) {
        target.expire(now);
    }

    @Override
    public CacheStats getStats() {
        return target.getStats();
    }
}
