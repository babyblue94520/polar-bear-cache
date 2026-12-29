package pers.clare.polarbearcache.impl;

/**
 * Defers mutations and notifications until commit when transaction synchronization
 * is active. Like Spring's transaction-aware cache, putIfAbsent and callable loads
 * remain immediate.
 */
public class TransactionCache extends BasicCache {

    protected TransactionCache(BasicCacheManager manager, String name,
                               long effectiveTime, boolean extension) {
        super(manager, name, effectiveTime, extension);
    }

    @Override
    public void put(Object key, Object value) {
        AfterCommit.run(() -> super.put(key, value), () -> super.onlyEvict(String.valueOf(key)));
    }

    @Override
    protected void putLoaded(Object key, Object value, LoadMark mark) {
        AfterCommit.run(() -> super.putLoaded(key, value, mark), () -> { });
    }

    @Override
    public void evict(Object key) {
        AfterCommit.run(() -> super.evict(key));
    }

    @Override
    public void clear() {
        AfterCommit.run(super::clear);
    }

    @Override
    public void putNotify(String key) {
        if (key == null) return;
        AfterCommit.run(() -> super.putNotify(key));
    }
}
