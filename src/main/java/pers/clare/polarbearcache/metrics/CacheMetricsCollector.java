package pers.clare.polarbearcache.metrics;

import java.util.concurrent.atomic.LongAdder;

public class CacheMetricsCollector {
    private final String cacheName;
    private final LongAdder hitCount = new LongAdder();
    private final LongAdder missCount = new LongAdder();
    private final LongAdder evictCount = new LongAdder();
    private final LongAdder clearCount = new LongAdder();
    private final LongAdder putCount = new LongAdder();

    public CacheMetricsCollector(String cacheName) {
        this.cacheName = cacheName;
    }

    public String getCacheName() {
        return cacheName;
    }

    public void recordHit() {
        hitCount.increment();
    }

    public void recordMiss() {
        missCount.increment();
    }

    public void recordEvict() {
        evictCount.increment();
    }

    public void recordEvict(long count) {
        if (count > 0) {
            evictCount.add(count);
        }
    }

    public void recordClear() {
        clearCount.increment();
    }

    public void recordPut() {
        putCount.increment();
    }

    public CacheStats toSnapshot() {
        long hits = Math.max(0, hitCount.sum());
        long misses = Math.max(0, missCount.sum());
        long evicts = Math.max(0, evictCount.sum());
        long clears = Math.max(0, clearCount.sum());
        long puts = Math.max(0, putCount.sum());
        return new CacheStats(cacheName, hits, misses, evicts, clears, puts);
    }
}
