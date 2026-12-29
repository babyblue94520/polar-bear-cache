package pers.clare.polarbearcache.metrics;

import java.util.concurrent.atomic.LongAdder;

public class CacheMetricsCollector {
    private final String cacheName;
    private final LongAdder hitCount = new LongAdder();
    private final LongAdder missCount = new LongAdder();
    private final LongAdder clearCount = new LongAdder();
    private final LongAdder putCount = new LongAdder();
    private final LongAdder bypassCount = new LongAdder();
    private final LongAdder keyEvictCount = new LongAdder();
    private final LongAdder expiredCount = new LongAdder();
    private final LongAdder recoveryClearCount = new LongAdder();
    private final LongAdder rejectedLoadCount = new LongAdder();
    private final LongAdder loadRetryCount = new LongAdder();

    public CacheMetricsCollector(String cacheName) {
        this.cacheName = cacheName;
    }

    public void recordHit() {
        hitCount.increment();
    }

    public void recordMiss() {
        missCount.increment();
    }

    public void recordBypass() {
        bypassCount.increment();
    }

    public void recordKeyEvict() {
        keyEvictCount.increment();
    }

    public void recordExpiration() {
        expiredCount.increment();
    }

    public void recordClear() {
        clearCount.increment();
    }

    public void recordRecoveryClear() {
        recoveryClearCount.increment();
    }

    public void recordPut() {
        putCount.increment();
    }

    public void recordRejectedLoad() {
        rejectedLoadCount.increment();
    }

    public void recordLoadRetry() {
        loadRetryCount.increment();
    }

    public CacheStats toSnapshot() {
        long hits = Math.max(0, hitCount.sum());
        long bypasses = Math.max(0, bypassCount.sum());
        long misses = Math.max(0, missCount.sum() + bypasses);
        long keyEvicts = Math.max(0, keyEvictCount.sum());
        long clears = Math.max(0, clearCount.sum());
        long puts = Math.max(0, putCount.sum());
        return new CacheStats(cacheName, hits, misses, keyEvicts, clears, puts, bypasses, keyEvicts,
                Math.max(0, expiredCount.sum()), Math.max(0, recoveryClearCount.sum()),
                Math.max(0, rejectedLoadCount.sum()), Math.max(0, loadRetryCount.sum()));
    }
}
