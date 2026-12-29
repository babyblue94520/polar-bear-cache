package pers.clare.polarbearcache.impl;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Defers a cache change until the transaction commits, or applies it immediately without one.
 */
final class AfterCommit implements TransactionSynchronization {
    private final Runnable change;
    private final Runnable whenUncertain;
    // Without an actual transaction, writes made before a failure are permanent.
    private final boolean reversible = TransactionSynchronizationManager.isActualTransactionActive();
    private boolean uncertain;
    private boolean started;

    private AfterCommit(Runnable change, Runnable whenUncertain) {
        this.change = change;
        this.whenUncertain = whenUncertain;
    }

    /**
     * For evictions and notifications, which are always safe.
     */
    static void run(Runnable change) {
        run(change, change);
    }

    /**
     * For storing a value, which may have been rolled back if the transaction returned to any savepoint.
     */
    static void run(Runnable change, Runnable whenUncertain) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new AfterCommit(change, whenUncertain));
        } else {
            change.run();
        }
    }

    @Override
    public void savepointRollback(Object savepoint) {
        uncertain = true;
    }

    @Override
    public void afterCommit() {
        started = true;
        (uncertain ? whenUncertain : change).run();
    }

    /**
     * Spring skips afterCommit for changes registered by another afterCommit callback,
     * and for those remaining after a callback fails.
     */
    @Override
    public void afterCompletion(int status) {
        if (started || status == STATUS_ROLLED_BACK && reversible) return;
        // The data may have been written, so evict but never store.
        if (status != STATUS_COMMITTED) uncertain = true;
        afterCommit();
    }
}
