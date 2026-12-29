package pers.clare.polarbearcache.impl;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.CommandLineRunner;
import org.springframework.cache.Cache;
import pers.clare.polarbearcache.*;
import pers.clare.polarbearcache.event.EventDataCodec;
import pers.clare.polarbearcache.metrics.CacheAvailability;
import pers.clare.polarbearcache.metrics.CacheMetricsProvider;
import pers.clare.polarbearcache.metrics.CacheStats;
import pers.clare.polarbearcache.proccessor.CacheAliveConfig;
import pers.clare.polarbearcache.proccessor.CacheAnnotationFactory;
import pers.clare.polarbearcache.support.CacheDependency;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;


public class BasicCacheManager implements
        PolarBearCacheManager, CommandLineRunner, DisposableBean, InitializingBean {
    private static final Logger log = LoggerFactory.getLogger(BasicCacheManager.class);

    private final ConcurrentMap<String, BiFunction<String, Object, Object>> evictHandlers = new ConcurrentHashMap<>();

    private final ConcurrentMap<String, List<Runnable>> clearHandlers = new ConcurrentHashMap<>();

    protected final ConcurrentMap<String, PolarBearCache> cacheMap = new ConcurrentHashMap<>(16);

    // Caches created before their @CacheAlive settings were found, such as by an earlier bean.
    private final ConcurrentMap<String, BasicCache> awaitingAlive = new ConcurrentHashMap<>();

    private static final String EVENT_PREFIX = "~pbc1~\n";
    private final String senderId = UUID.randomUUID().toString();
    // Beyond this, a single clear-all notification replaces the retained ones, so a long outage cannot exhaust memory.
    static final int MAX_FAILED_NOTIFICATIONS = 10_000;
    private final ConcurrentMap<String, FailedNotification> failedNotifications = new ConcurrentHashMap<>();

    private static final class FailedNotification {
        final String message;

        FailedNotification(String message) {
            this.message = message;
        }
    }

    private final CacheAnnotationFactory cacheAnnotationFactory;


    private final PolarBearCacheProperties properties;


    private final PolarBearCacheDependencies cacheDependencies;

    private final PolarBearCacheEventService eventService;

    private final LongAdder notificationRetries = new LongAdder();

    private final CacheMetricsProvider metricsProvider = new CacheMetricsProvider() {
        @Override
        public CacheAvailability getAvailability() {
            if (eventService == null) return CacheAvailability.AVAILABLE;
            if (!eventService.isAvailable()) return CacheAvailability.EVENT_SERVICE_UNAVAILABLE;
            if (recoveryActive.get()) return CacheAvailability.RECOVERING;
            if (eventService.getInvalidationVersion() != invalidationVersion) {
                return CacheAvailability.RECOVERY_REQUIRED;
            }
            return CacheAvailability.AVAILABLE;
        }

        @Override
        public CacheStats getStats(String cacheName) {
            PolarBearCache cache = cacheMap.get(cacheName);
            CacheStats stats = cache == null ? null : cache.getStats();
            return stats != null ? stats : new CacheStats(cacheName, 0, 0, 0, 0, 0);
        }

        @Override
        public long getNotificationRetryCount() {
            return notificationRetries.sum();
        }

        @Override
        public Map<String, CacheStats> getAllStats() {
            Map<String, CacheStats> snapshots = new HashMap<>();
            cacheMap.forEach((name, cache) -> {
                CacheStats stats = cache.getStats();
                if (stats != null) snapshots.put(name, stats);
            });
            return Collections.unmodifiableMap(snapshots);
        }
    };

    private final ScheduledExecutorService executor = Executors.newScheduledThreadPool(1);
    private volatile long invalidationVersion;
    private final AtomicBoolean recoveryActive = new AtomicBoolean();
    private final AtomicInteger fullClears = new AtomicInteger();
    private final AtomicInteger bypasses = new AtomicInteger();

    public BasicCacheManager(
            CacheAnnotationFactory cacheAnnotationFactory
            , PolarBearCacheProperties properties
            , PolarBearCacheDependencies cacheDependencies
            , PolarBearCacheEventService eventService
    ) {
        this.cacheAnnotationFactory = cacheAnnotationFactory;
        this.properties = properties;
        this.cacheDependencies = cacheDependencies;
        this.eventService = eventService;
        this.invalidationVersion = eventService == null ? 0 : eventService.getInvalidationVersion();
    }

    @Override
    public void afterPropertiesSet() {
        cacheAnnotationFactory.onCacheAlive(this::applyAlive);
        if (eventService != null) eventService.addListener(this::receive);
    }

    @Override
    public void run(String... args) {
        long delay = 60000;
        executor.scheduleWithFixedDelay(this::expire, delay, delay, TimeUnit.MILLISECONDS);
        if (eventService != null) {
            long retryDelay = properties.getNotificationRetryInterval().toMillis();
            executor.scheduleWithFixedDelay(this::retryNotifications, retryDelay, retryDelay, TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public void destroy() {
        executor.shutdownNow();
    }

    public void expire() {
        long now = System.currentTimeMillis();
        cacheMap.forEach((name, cache) -> {
            try {
                cache.expire(now);
            } catch (RuntimeException e) {
                // An exception would cancel the scheduled cleanup for good.
                log.error("Cache expiration failed {}", name, e);
            }
        });
    }

    @Override
    public Cache getCache(String name) {
        return cacheMap.computeIfAbsent(name, createCache);
    }

    public PolarBearCache getCacheOrNull(String name) {
        return cacheMap.get(name);
    }

    protected PolarBearCache createCache(String name) {
        BasicCache cache = new TransactionCache(this, name, properties.getEffectiveTime(), properties.isExtension());
        // Register first, so settings found concurrently are applied by one side or the other.
        awaitingAlive.put(name, cache);
        applyAlive(name);
        return cache;
    }

    private void applyAlive(String name) {
        CacheAliveConfig config = cacheAnnotationFactory.getCacheAlive(name);
        if (config == null) return;
        BasicCache cache = awaitingAlive.remove(name);
        if (cache != null) cache.applyAlive(config);
    }

    @Override
    public CacheMetricsProvider getMetricsProvider() {
        return metricsProvider;
    }

    @Override
    public Collection<String> getCacheNames() {
        return Collections.unmodifiableSet(cacheMap.keySet());
    }

    private final Function<? super String, ? extends PolarBearCache> createCache = this::createCache;

    /**
     * Evict cache data and publish evict event
     */
    public void evict(String name, String key) {
        if (name == null || key == null) return;
        var cache = getCache(name);
        if (cache != null) {
            cache.evict(key);
        }
    }

    /**
     * Evict cache data
     */
    public void onlyEvict(String name, String key) {
        if (name == null || key == null) return;
        PolarBearCache cache = getCacheOrNull(name);
        if (cache != null) {
            cache.onlyEvict(key);
        }
        evictDependents(name, key);
        log.debug("evict {} {}", name, key);
    }

    /**
     * Publish event
     */
    public void evictNotify(String name, String key) {
        publish(EventDataCodec.encode(name) + "\n" + EventDataCodec.encode(key));
    }

    /**
     * Clear cache and publish clear event
     */
    public void clear(String name) {
        if (name == null) return;
        var cache = getCache(name);
        if (cache != null) {
            cache.clear();
        }
    }

    /**
     * Clear cache
     */
    public void onlyClear(String name) {
        if (name == null) return;
        PolarBearCache cache = getCacheOrNull(name);
        boolean dispatch = cache == null || clearStorage(cache);
        clearDependents(name);
        if (dispatch) dispatchClear(name);
        log.debug("clear {}", name);
    }

    /**
     * Publish clear event
     */
    @Override
    public void clearNotify(String name) {
        publish(EventDataCodec.encode(name));
    }

    /**
     * Clear all cache data and publish clear all event
     */
    public void clear() {
        AfterCommit.run(() -> {
            onlyClear();
            clearAllNotify();
        });
    }

    /**
     * Clear all cache data
     */
    public void onlyClear() {
        fullClears.incrementAndGet();
        try {
            // Eviction handlers read the data source, so reload their caches before others read them.
            Set<String> reloadable = new HashSet<>(evictHandlers.keySet());
            clearAll(reloadable::contains);
            // Bypass caches meanwhile, or a load could copy old data from a cache not cleared yet.
            bypasses.incrementAndGet();
            try {
                clearAll(name -> !reloadable.contains(name));
            } finally {
                bypasses.decrementAndGet();
            }
        } finally {
            fullClears.decrementAndGet();
        }
        clearHandlers.forEach((name, handlers) -> {
            PolarBearCache cache = cacheMap.get(name);
            if (cache == null || cache instanceof BasicCache) run(handlers);
        });
    }

    private void clearAll(Predicate<String> names) {
        cacheMap.forEach((name, cache) -> {
            if (names.test(name)) clearStorage(cache);
        });
    }

    /**
     * Returns whether the caller must run the onClear handlers.
     */
    private boolean clearStorage(PolarBearCache cache) {
        if (cache instanceof BasicCache) {
            ((BasicCache) cache).clearStorage();
            return true;
        }
        clearCustom(cache);
        return false;
    }

    private boolean clearCustom(PolarBearCache cache) {
        try {
            cache.onlyClear();
            return true;
        } catch (RuntimeException e) {
            // Other caches must still be cleared and other instances notified.
            log.error("Cache clear failed {}", cache.getName(), e);
            return false;
        }
    }

    /**
     * Publish clear all event
     */
    public void clearAllNotify() {
        publish("");
    }

    private void publish(String body) {
        if (eventService == null) return;
        String message = EVENT_PREFIX + senderId + "\n" + body;
        attemptNotification(body, message, failedNotifications.get(body));
    }

    private boolean attemptNotification(String body, String message, FailedNotification previous) {
        if (eventService == null) return true;
        try {
            eventService.send(message);
            // Remove only the record observed before sending, never a newer failure.
            if (previous != null) failedNotifications.remove(body, previous);
            return true;
        } catch (RuntimeException e) {
            // Each failure gets a fresh identity, including failures of the same retry.
            failedNotifications.put(body, new FailedNotification(message));
            if (failedNotifications.size() > MAX_FAILED_NOTIFICATIONS) mergeFailedNotifications();
            log.error("Cache notification failed; retained for retry", e);
            return false;
        }
    }

    private void mergeFailedNotifications() {
        // Remove only what was recorded before the clear-all, which may be sent at any time from now on.
        Map<String, FailedNotification> merged = new HashMap<>(failedNotifications);
        merged.remove("");
        failedNotifications.put("", new FailedNotification(EVENT_PREFIX + senderId + "\n"));
        merged.forEach(failedNotifications::remove);
    }

    void retryNotifications() {
        for (Map.Entry<String, FailedNotification> entry : failedNotifications.entrySet()) {
            String body = entry.getKey();
            FailedNotification pending = entry.getValue();
            if (failedNotifications.get(body) == pending) {
                notificationRetries.increment();
                if (!attemptNotification(body, pending.message, pending)) return;
            }
        }
    }

    public void evictDependents(String name, String key) {
        if (name == null || key == null) return;
        invalidateDependents(new Target(name, key));
    }

    public void clearDependents(String name) {
        if (name == null) return;
        invalidateDependents(new Target(name, null));
    }

    /**
     * One key of a cache, or all of them if the key is {@code null}.
     */
    private static final class Target {
        final String name;
        final String key;

        Target(String name, String key) {
            this.name = name;
            this.key = key;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Target && name.equals(((Target) other).name)
                    && Objects.equals(key, ((Target) other).key);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, key);
        }
    }

    /**
     * Invalidates each dependent only after everything it depends on,
     * or a load in between could rebuild it from a source not invalidated yet.
     */
    private void invalidateDependents(Target source) {
        if (cacheDependencies == null) return;
        Set<Target> visited = new HashSet<>();
        visited.add(source);
        // The caller decides whether the source itself is cleared.
        visited.add(new Target(source.name, null));
        Set<String> path = new HashSet<>();
        path.add(source.name);
        Deque<Target> ordered = new ArrayDeque<>();
        collectDependents(source, visited, path, ordered);

        List<String> cleared = new ArrayList<>();
        for (Target target : ordered) {
            PolarBearCache cache = getCacheOrNull(target.name);
            if (cache == null) continue;
            if (target.key == null) {
                if (clearStorage(cache)) cleared.add(target.name);
            } else {
                try {
                    cache.onlyEvict(target.key);
                } catch (RuntimeException e) {
                    log.error("Cache eviction failed {}", target.name, e);
                }
            }
        }
        // onClear handlers run after every dependent cache is invalidated.
        cleared.forEach(this::dispatchClear);
    }

    /**
     * Adds each dependent in front of its own dependents, which are collected first.
     */
    private void collectDependents(Target source, Set<Target> visited, Set<String> path, Deque<Target> ordered) {
        Collection<CacheDependency> dependents = cacheDependencies.find(source.name);
        if (dependents == null) return;
        for (CacheDependency dependent : dependents) {
            Target target = resolveDependent(source, dependent);
            if (target == null) continue;
            // Converted keys could differ on every round of a cyclic dependency.
            boolean cyclic = target.key != null && path.contains(target.name);
            if (cyclic || !visited.add(target)) continue;
            boolean entered = path.add(target.name);
            collectDependents(target, visited, path, ordered);
            if (entered) path.remove(target.name);
            ordered.addFirst(target);
        }
    }

    private Target resolveDependent(Target source, CacheDependency dependent) {
        String name = dependent.getName();
        if (name == null) return null;
        if (source.key == null || Boolean.TRUE.equals(dependent.getAllEntries())) return new Target(name, null);
        try {
            String key = dependent.getKeyConverter().apply(source.key);
            return key == null ? null : new Target(name, key);
        } catch (RuntimeException e) {
            log.error("Key conversion failed, clearing dependent cache {}", name, e);
            return new Target(name, null);
        }
    }

    @SuppressWarnings({"unused", "unchecked"})
    public <T> void onEvict(String cacheName, BiFunction<String, T, T> handler) {
        if (evictHandlers.put(cacheName, (BiFunction<String, Object, Object>) handler) != null) {
            log.warn("{} evict refresh handler duplicate.", cacheName);
        }
    }

    public void onClear(String cacheName, Runnable runnable) {
        clearHandlers.computeIfAbsent(cacheName, key -> new CopyOnWriteArrayList<>()).add(runnable);
    }

    void dispatchClear(String name) {
        run(clearHandlers.get(name));
    }

    void run(Collection<Runnable> list) {
        if (list == null) return;
        for (Runnable runnable : list) {
            try {
                runnable.run();
            } catch (Exception e) {
                log.error(e.getMessage(), e);
            }
        }
    }

    BiFunction<String, Object, Object> getEvictHandler(String name) {
        return evictHandlers.get(name);
    }

    /**
     * Whether all caches are being cleared, including the reloads by onEvict handlers.
     */
    boolean isClearingAll() {
        return fullClears.get() > 0;
    }

    /**
     * Whether reads must skip every cache, because some still hold data that is being cleared.
     */
    boolean isBypassed() {
        return bypasses.get() > 0;
    }

    public boolean isCacheable() {
        if (eventService == null) return true;
        if (!eventService.isAvailable()) return false;
        long version = eventService.getInvalidationVersion();
        if (version == invalidationVersion) return true;
        return recoverCache();
    }

    private boolean recoverCache() {
        if (eventService == null) return true;
        if (!recoveryActive.compareAndSet(false, true)) return false;
        try {
            if (!eventService.isAvailable()) return false;
            long version = eventService.getInvalidationVersion();
            if (version == invalidationVersion) return true;
            // Discard stale data directly: eviction handlers can repopulate it.
            boolean discarded = true;
            for (PolarBearCache cache : cacheMap.values()) {
                if (cache instanceof BasicCache) ((BasicCache) cache).discardStorage();
                else discarded &= clearCustom(cache);
            }
            // Keep bypassing and try again on the next read, rather than fail it or use old data.
            if (!discarded) return false;
            // The event service increments its version on every possible outage.
            if (!eventService.isAvailable() || eventService.getInvalidationVersion() != version) return false;
            invalidationVersion = version;
            return true;
        } finally {
            recoveryActive.set(false);
        }
    }

    void receive(String data) {
        if (data != null && data.startsWith(EVENT_PREFIX)) {
            int end = data.indexOf('\n', EVENT_PREFIX.length());
            if (end < 0) return;
            String origin = data.substring(EVENT_PREFIX.length(), end);
            try {
                if (!UUID.fromString(origin).toString().equals(origin)) return;
            } catch (IllegalArgumentException e) {
                return;
            }
            if (senderId.equals(origin)) return;
            data = data.substring(end + 1);
        }
        // Legacy notifications have no origin and are always treated as remote.
        if (data == null || data.isEmpty()) {
            onlyClear();
            return;
        }

        int separator = data.indexOf('\n');
        if (separator < 0) {
            String name = EventDataCodec.decode(data);
            onlyClear(name);
            return;
        }

        String name = EventDataCodec.decode(data.substring(0, separator));
        String key = EventDataCodec.decode(data.substring(separator + 1));
        onlyEvict(name, key);
    }
}
