package pers.clare.polarbearcache;

import org.springframework.cache.Cache;
import org.springframework.lang.Nullable;
import pers.clare.polarbearcache.metrics.CacheStats;

@SuppressWarnings("unused")
public interface PolarBearCache extends Cache {

    Object getValue(String key);

    void putNotify(String key);

    void onlyEvict(String key);

    void onlyClear();

    void expire(long now);

    /**
     * Returns a statistics snapshot, or {@code null} when this cache does not collect metrics.
     */
    @Nullable
    default CacheStats getStats() {
        return null;
    }
}
