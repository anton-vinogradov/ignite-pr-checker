package com.github.igniteprchecker.analysis;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** A tiny thread-safe cache whose entries expire after a fixed TTL. */
final class TtlCache<K, V> {
    private final ConcurrentMap<K, Entry<V>> map = new ConcurrentHashMap<>();
    private final long ttlMs;
    private final LongSupplier nowMs;

    TtlCache(long ttlMs) {
        this(ttlMs, System::currentTimeMillis);
    }

    TtlCache(long ttlMs, LongSupplier nowMs) {
        this.ttlMs = ttlMs;
        this.nowMs = nowMs;
    }

    /**
     * Returns the cached value if still fresh, otherwise loads it and caches it. A concurrent miss
     * may load more than once (the loader is expected to be idempotent), which avoids holding a lock
     * across the (network) load.
     */
    V get(K key, Supplier<V> loader) {
        return peek(key).orElseGet(() -> {
            V value = loader.get();
            put(key, value);
            return value;
        });
    }

    /** The cached value if present and still fresh; never loads. */
    Optional<V> peek(K key) {
        Entry<V> e = map.get(key);
        if (e != null && nowMs.getAsLong() < e.expiresAt())
            return Optional.of(e.value());

        return Optional.empty();
    }

    void put(K key, V value) {
        map.put(key, new Entry<>(value, nowMs.getAsLong() + ttlMs));
    }

    /**
     * Replaces the value of a fresh entry and keeps its expiry: a value checked again without being fetched
     * again is no younger than it was.
     */
    void replace(K key, V value) {
        map.computeIfPresent(key,
            (k, e) -> nowMs.getAsLong() < e.expiresAt() ? new Entry<>(value, e.expiresAt()) : e);
    }

    /** Atomically computes and stores a fresh entry, passing the current value and whether it is still unexpired. */
    V compute(K key, java.util.function.BiFunction<V, Boolean, V> remapper) {
        long now = nowMs.getAsLong();
        Entry<V> updated = map.compute(key, (k, existing) -> {
            boolean fresh = existing != null && now < existing.expiresAt();
            V next = remapper.apply(existing == null ? null : existing.value(), fresh);
            if (next == null)
                return null;
            long exp = existing != null && fresh && next == existing.value() ? existing.expiresAt() : now + ttlMs;
            return new Entry<>(next, exp);
        });
        return updated == null ? null : updated.value();
    }

    /** Atomically updates an unexpired entry in place, preserving its expiry. */
    Optional<V> updateFresh(K key, java.util.function.UnaryOperator<V> updater) {
        long now = nowMs.getAsLong();
        Entry<V> updated = map.computeIfPresent(key, (k, existing) -> {
            if (now >= existing.expiresAt())
                return existing;
            V next = updater.apply(existing.value());
            return next == null || next == existing.value() ? existing : new Entry<>(next, existing.expiresAt());
        });
        return updated != null && now < updated.expiresAt() ? Optional.of(updated.value()) : Optional.empty();
    }

    /** Restarts an existing entry's TTL (even an expired one) — for values that cannot go stale. */
    void touch(K key) {
        map.computeIfPresent(key, (k, e) -> new Entry<>(e.value(), nowMs.getAsLong() + ttlMs));
    }

    int size() {
        return map.size();
    }

    /** Drops entries whose TTL has passed. Expired entries are otherwise never removed (reads only
     * skip them), so without this sweep the map would grow for as long as the process lives. */
    void evictExpired() {
        long now = nowMs.getAsLong();
        map.entrySet().removeIf(e -> now >= e.getValue().expiresAt());
    }

    /** Drops every entry; returns how many were removed. */
    int clear() {
        int n = map.size();
        map.clear();

        return n;
    }

    /** The values of all still-fresh entries. */
    List<V> freshValues() {
        long now = nowMs.getAsLong();
        List<V> out = new ArrayList<>();

        map.forEach((k, e) -> {
            if (now < e.expiresAt())
                out.add(e.value());
        });

        return out;
    }

    /** The still-fresh entries, with their expiry, for a disk snapshot. */
    List<Snapshot<K, V>> export() {
        long now = nowMs.getAsLong();
        List<Snapshot<K, V>> out = new ArrayList<>();

        map.forEach((k, e) -> {
            if (now < e.expiresAt())
                out.add(new Snapshot<>(k, e.value(), e.expiresAt()));
        });

        return out;
    }

    /**
     * Repopulate from a snapshot, giving every entry a FRESH TTL rather than honouring the stored
     * expiry. Only for entries keyed by immutable identities (a build's result never changes): an
     * "expired" snapshot entry is still correct — reviving it turns a redeploy's cold-start burst
     * into cache hits; staleness is handled by the serve-path refresh and the build-id change check.
     */
    void importAll(List<Snapshot<K, V>> entries) {
        long freshExpiry = nowMs.getAsLong() + ttlMs;

        for (Snapshot<K, V> s : entries)
            map.put(s.key(), new Entry<>(s.value(), freshExpiry));
    }

    /**
     * Repopulate from a snapshot, keeping each entry's stored expiry and dropping the ones already
     * past it. For values that keep changing under the same key (a test's master history is a window
     * of its latest runs): after a downtime longer than the TTL such an entry may be wrong, and
     * reviving it would serve it for another full TTL.
     */
    void importUnexpired(List<Snapshot<K, V>> entries) {
        long now = nowMs.getAsLong();

        for (Snapshot<K, V> s : entries)
            if (now < s.expiresAt())
                map.put(s.key(), new Entry<>(s.value(), s.expiresAt()));
    }

    private record Entry<V>(V value, long expiresAt) {
    }

    /** A persisted cache entry: key, value, and the absolute epoch-ms it expires at. */
    record Snapshot<K, V>(K key, V value, long expiresAt) {
    }
}
