package pers.clare.polarbearcache.metrics;

public class CacheStats {
    private final String cacheName;
    private final long hitCount;
    private final long missCount;
    private final long evictCount;
    private final long clearCount;
    private final long putCount;
    private final long bypassCount;
    private final long keyEvictCount;
    private final long regexEvictCount;
    private final long expiredCount;
    private final long recoveryClearCount;

    public CacheStats(
            String cacheName
            , long hitCount
            , long missCount
            , long evictCount
            , long clearCount
            , long putCount
    ) {
        this(cacheName, hitCount, missCount, evictCount, clearCount, putCount, 0, 0, 0, 0, 0);
    }

    CacheStats(
            String cacheName
            , long hitCount
            , long missCount
            , long evictCount
            , long clearCount
            , long putCount
            , long bypassCount
            , long keyEvictCount
            , long regexEvictCount
            , long expiredCount
            , long recoveryClearCount
    ) {
        this.cacheName = cacheName;
        this.hitCount = hitCount;
        this.missCount = missCount;
        this.evictCount = evictCount;
        this.clearCount = clearCount;
        this.putCount = putCount;
        this.bypassCount = bypassCount;
        this.keyEvictCount = keyEvictCount;
        this.regexEvictCount = regexEvictCount;
        this.expiredCount = expiredCount;
        this.recoveryClearCount = recoveryClearCount;
    }

    public CacheStats(
            String cacheName
            , long hitCount
            , long missCount
            , long evictCount
    ) {
        this(cacheName, hitCount, missCount, evictCount, 0, 0);
    }

    public String getCacheName() {
        return cacheName;
    }

    public long getHitCount() {
        return hitCount;
    }

    /**
     * Returns the number of reads without a valid cached value, including reads whose loader failed.
     */
    public long getMissCount() {
        return missCount;
    }

    /**
     * Returns the number of entries removed by key or pattern eviction.
     * Reloads, whole-cache clears, and expiration are excluded.
     */
    public long getEvictCount() {
        return evictCount;
    }

    /** Returns the number of reads that bypassed an unavailable cache, also counted as misses. */
    public long getBypassCount() {
        return bypassCount;
    }

    /** Returns the number of entries removed by single-key eviction. */
    public long getKeyEvictCount() {
        return keyEvictCount;
    }

    /** Returns the number of entries removed by regex eviction. */
    public long getRegexEvictCount() {
        return regexEvictCount;
    }

    /** Returns the number of expired entries removed or replaced by TTL handling. */
    public long getExpiredCount() {
        return expiredCount;
    }

    public long getClearCount() {
        return clearCount;
    }

    /** Returns the number of times this cache's storage was discarded during recovery. */
    public long getRecoveryClearCount() {
        return recoveryClearCount;
    }

    public long getPutCount() {
        return putCount;
    }

    public long getRequestCount() {
        return hitCount + missCount;
    }

    public double getHitRate() {
        long requestCount = getRequestCount();
        return requestCount == 0 ? 0.0 : (double) hitCount / requestCount;
    }

    public double getMissRate() {
        long requestCount = getRequestCount();
        return requestCount == 0 ? 0.0 : (double) missCount / requestCount;
    }

    @Override
    public String toString() {
        return "CacheStats{" +
                "cacheName='" + cacheName + '\'' +
                ", hitCount=" + hitCount +
                ", missCount=" + missCount +
                ", bypassCount=" + bypassCount +
                ", evictCount=" + evictCount +
                ", keyEvictCount=" + keyEvictCount +
                ", regexEvictCount=" + regexEvictCount +
                ", expiredCount=" + expiredCount +
                ", clearCount=" + clearCount +
                ", recoveryClearCount=" + recoveryClearCount +
                ", putCount=" + putCount +
                ", requestCount=" + getRequestCount() +
                ", hitRate=" + getHitRate() +
                ", missRate=" + getMissRate() +
                '}';
    }
}
