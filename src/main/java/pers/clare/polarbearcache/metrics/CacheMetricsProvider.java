package pers.clare.polarbearcache.metrics;

import java.util.Map;

public interface CacheMetricsProvider {

    /**
     * Observes manager readiness without starting cache recovery.
     */
    default CacheAvailability getAvailability() {
        return CacheAvailability.UNKNOWN;
    }

    /**
     * Returns the statistics snapshot for a cache. Unknown caches and caches without
     * metrics return a snapshot with zero counts.
     */
    CacheStats getStats(String cacheName);

    /**
     * Returns the number of attempts to resend a failed notification, whether or not they succeeded.
     */
    default long getNotificationRetryCount() {
        return 0;
    }

    /**
     * Returns statistics snapshots for all caches that collect metrics.
     */
    Map<String, CacheStats> getAllStats();
}
