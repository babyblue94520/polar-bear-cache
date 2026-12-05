package pers.clare.polarbearcache.metrics;

public class CacheStats {
    private final String cacheName;
    private final long hitCount;
    private final long missCount;
    private final long evictCount;
    private final long clearCount;
    private final long putCount;

    public CacheStats(
            String cacheName
            , long hitCount
            , long missCount
            , long evictCount
            , long clearCount
            , long putCount
    ) {
        this.cacheName = cacheName;
        this.hitCount = hitCount;
        this.missCount = missCount;
        this.evictCount = evictCount;
        this.clearCount = clearCount;
        this.putCount = putCount;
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

    public long getClearCount() {
        return clearCount;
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
                ", evictCount=" + evictCount +
                ", clearCount=" + clearCount +
                ", putCount=" + putCount +
                ", requestCount=" + getRequestCount() +
                ", hitRate=" + getHitRate() +
                ", missRate=" + getMissRate() +
                '}';
    }
}
