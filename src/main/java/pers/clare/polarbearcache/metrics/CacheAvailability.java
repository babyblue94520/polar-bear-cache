package pers.clare.polarbearcache.metrics;

/** Readiness of a local cache manager to serve cached data. */
public enum CacheAvailability {
    AVAILABLE,
    EVENT_SERVICE_UNAVAILABLE,
    RECOVERY_REQUIRED,
    RECOVERING,
    UNKNOWN
}
