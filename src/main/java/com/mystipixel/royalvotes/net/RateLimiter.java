package com.mystipixel.royalvotes.net;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * A token bucket per key: each key may spend {@code permits} at once and earns them back evenly over the
 * window. Bounded: once {@code maxKeys} are tracked, keys whose bucket has refilled are forgotten, and if
 * every tracked key is still mid-window a new key is let through untracked rather than growing the map.
 */
public final class RateLimiter<K> {

    private static final int DEFAULT_MAX_KEYS = 65_536;

    // whole nanoseconds of earned time rather than fractional permits, so nothing is lost to rounding
    private static final class Bucket {
        long credit;
        long last;
    }

    private final int permits;
    private final long costNanos;
    private final long fullNanos;
    private final int maxKeys;
    private final LongSupplier nanoClock;
    private final Map<K, Bucket> buckets = new HashMap<>();
    private boolean purged;
    private long lastPurge;

    public RateLimiter(int permits, long windowNanos) {
        this(permits, windowNanos, DEFAULT_MAX_KEYS, System::nanoTime);
    }

    RateLimiter(int permits, long windowNanos, int maxKeys, LongSupplier nanoClock) {
        this.permits = Math.max(1, permits);
        this.costNanos = Math.max(1, windowNanos / this.permits);
        this.fullNanos = costNanos * this.permits;
        this.maxKeys = Math.max(1, maxKeys);
        this.nanoClock = nanoClock;
    }

    public int permits() {
        return permits;
    }

    /** Take one permit for the key; false when it has none left right now. */
    public synchronized boolean tryAcquire(K key) {
        long now = nanoClock.getAsLong();
        Bucket bucket = buckets.get(key);
        if (bucket == null) {
            // the purge walks every key, so while the map stays full it runs at most once per permit time
            if (buckets.size() >= maxKeys && (!purged || now - lastPurge >= costNanos)) {
                purged = true;
                lastPurge = now;
                buckets.values().removeIf(old -> now - old.last >= fullNanos - old.credit);
            }
            if (buckets.size() >= maxKeys) {
                return true;
            }
            bucket = new Bucket();
            bucket.credit = fullNanos;
            buckets.put(key, bucket);
        } else {
            bucket.credit = Math.min(fullNanos, bucket.credit + Math.max(0, now - bucket.last));
        }
        bucket.last = now;
        if (bucket.credit < costNanos) {
            return false;
        }
        bucket.credit -= costNanos;
        return true;
    }

    synchronized int tracked() {
        return buckets.size();
    }
}
