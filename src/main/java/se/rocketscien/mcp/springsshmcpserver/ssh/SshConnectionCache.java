package se.rocketscien.mcp.springsshmcpserver.ssh;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Keeps built chains alive between executions, keyed by {@link ChainKey}, so a client that issues several
 * commands reuses one connection build instead of paying connection and authentication per command.
 *
 * <p>Concurrency model: one {@link Entry} per key, holding the chain and an in-use counter under its own
 * lock. The lock is held for borrow, rebuild and return only; execution happens outside it so parallel
 * commands multiplex over one chain. A chain is rebuilt when the liveness check fails, and closed by the
 * idle sweep (never while in use), by {@link #evictServer} (even while in use: an administrator changed
 * a server the chain runs through, and letting a stale authentication live is worse than failing the
 * command in flight), or by {@link #closeAll}.
 *
 * <p>Lock order: the capacity monitor is never held while blocking on an entry lock. The capacity guard
 * selects a victim with {@code tryLock} only and closes it outside the monitor, so an acquire that holds
 * its entry lock and waits for capacity cannot deadlock against an eviction that holds capacity.
 *
 * @param <C> the built chain type
 */
class SshConnectionCache<C> {

    private final Duration idleTtl;
    private final int maxPerSession;
    private final int maxTotal;
    private final Map<ChainKey, Entry<C>> entries = new ConcurrentHashMap<>();
    private final Object capacityLock = new Object();
    private final AtomicReference<Consumer<C>> closer = new AtomicReference<>(chain -> {
    });

    SshConnectionCache(Duration idleTtl, int maxPerSession, int maxTotal) {
        this.idleTtl = idleTtl;
        this.maxPerSession = maxPerSession;
        this.maxTotal = maxTotal;
    }

    /** How to release a chain's resources; set once during wiring, before any chain is stored. */
    void setCloser(Consumer<C> closer) {
        this.closer.set(closer);
    }

    CachedChain<C> acquire(ChainKey key, Supplier<C> builder, Predicate<C> alive) {
        Entry<C> entry = entries.computeIfAbsent(key, Entry::new);
        entry.lock.lock();
        try {
            if (entry.chain != null && !alive.test(entry.chain)) {
                closeQuietly(entry.chain);
                entry.chain = null;
            }
            if (entry.chain == null) {
                makeRoom(key);
                entry.chain = builder.get();
            }
            entry.inUse++;
            entry.lastUsedAt = Instant.now();
            return new CachedChain<>(entry, entry.chain);
        } finally {
            entry.lock.unlock();
        }
    }

    void release(CachedChain<C> borrowed) {
        Entry<C> entry = borrowed.entry;
        entry.lock.lock();
        try {
            entry.inUse--;
            entry.lastUsedAt = Instant.now();
        } finally {
            entry.lock.unlock();
        }
    }

    /**
     * Drops the chain of the given borrow, e.g. after an execution failed on it, so the next acquire rebuilds.
     * A chain that was rebuilt while the failed command ran is left alone: it is fresher evidence of life
     * than this borrow.
     */
    void invalidate(CachedChain<C> borrowed) {
        Entry<C> entry = borrowed.entry;
        entry.lock.lock();
        try {
            if (entry.chain != borrowed.chain) {
                return;
            }
            if (entries.remove(entry.key, entry)) {
                closeQuietly(borrowed.chain);
                entry.chain = null;
            }
        } finally {
            entry.lock.unlock();
        }
    }

    /** Drops every chain routed through {@code serverId}, in-use included: its credentials may be stale. */
    void evictServer(Long serverId) {
        for (Map.Entry<ChainKey, Entry<C>> mapEntry : entries.entrySet()) {
            if (mapEntry.getKey().serverIds().contains(serverId)) {
                Entry<C> entry = mapEntry.getValue();
                if (entries.remove(mapEntry.getKey(), entry)) {
                    closeEntry(entry);
                }
            }
        }
    }

    /** Closes and removes idle chains older than the TTL; in-use chains are left alone. */
    int sweep(Instant now) {
        int closedCount = 0;
        for (Map.Entry<ChainKey, Entry<C>> mapEntry : entries.entrySet()) {
            Entry<C> entry = mapEntry.getValue();
            entry.lock.lock();
            try {
                if (entry.inUse > 0) {
                    continue;
                }
                boolean expired = entry.chain == null || Duration.between(entry.lastUsedAt, now).compareTo(idleTtl) > 0;
                if (expired && entries.remove(mapEntry.getKey(), entry)) {
                    if (entry.chain != null) {
                        closeQuietly(entry.chain);
                        entry.chain = null;
                        closedCount++;
                    }
                }
            } finally {
                entry.lock.unlock();
            }
        }
        return closedCount;
    }

    void closeAll() {
        for (Map.Entry<ChainKey, Entry<C>> mapEntry : Map.copyOf(entries).entrySet()) {
            Entry<C> entry = mapEntry.getValue();
            if (entries.remove(mapEntry.getKey(), entry)) {
                closeEntry(entry);
            }
        }
    }

    int cachedCount() {
        return (int) entries.values().stream().filter(entry -> entry.chain != null).count();
    }

    /**
     * Must be called with the acquiring entry's lock held, before the build that needs room. Evicts the
     * oldest idle chain until the new one fits, or rejects the build when everything is in use.
     */
    private void makeRoom(ChainKey key) {
        List<C> toClose = new ArrayList<>();
        synchronized (capacityLock) {
            while (countChains(e -> Objects.equals(e.getKey().sessionId(), key.sessionId())) >= maxPerSession) {
                if (!evictOldestIdle(e -> Objects.equals(e.getKey().sessionId(), key.sessionId()), toClose)) {
                    throw new IllegalStateException(
                            "SSH connection cache is full (" + maxPerSession + " chains) and no idle chain can be evicted");
                }
            }
            while (countChains(e -> true) >= maxTotal) {
                if (!evictOldestIdle(e -> true, toClose)) {
                    throw new IllegalStateException(
                            "SSH connection cache is full (" + maxTotal + " chains) and no idle chain can be evicted");
                }
            }
        }
        toClose.forEach(this::closeQuietly);
    }

    /**
     * Chains that occupy capacity: stored, or in flight inside a locked acquire (a chain being built is not
     * stored yet but already costs a slot). The probe is a {@code tryLock} of an instant, so the count is
     * approximate under races, which is all the capacity guard promises.
     */
    private int countChains(Predicate<Map.Entry<ChainKey, Entry<C>>> filter) {
        return (int) entries.entrySet().stream()
                .filter(filter)
                .filter(e -> {
                    Entry<C> entry = e.getValue();
                    if (entry.chain != null) {
                        return true;
                    }
                    if (entry.lock.tryLock()) {
                        entry.lock.unlock();
                        return false;
                    }
                    return true;
                })
                .count();
    }

    /**
     * Removes the oldest chain that is provably idle and queues it for closing. Candidates are inspected
     * with {@code tryLock} only: an entry whose lock is held is being borrowed or built and is skipped,
     * never waited for, which is what keeps this code clear of the capacity/entry lock inversion. Closing
     * is deferred to {@code toClose}, outside the capacity monitor, so a slow socket close cannot stall
     * another session's acquire. Returns whether anything was evicted.
     */
    private boolean evictOldestIdle(Predicate<Map.Entry<ChainKey, Entry<C>>> filter, List<C> toClose) {
        var candidates = entries.entrySet().stream()
                .filter(filter)
                .filter(e -> e.getValue().chain != null)
                .sorted(Comparator.comparing(e -> e.getValue().lastUsedAt))
                .toList();
        for (Map.Entry<ChainKey, Entry<C>> candidate : candidates) {
            Entry<C> entry = candidate.getValue();
            if (!entry.lock.tryLock()) {
                continue;
            }
            try {
                if (entry.inUse > 0 || entry.chain == null) {
                    continue;
                }
                if (!entries.remove(candidate.getKey(), entry)) {
                    continue;
                }
                toClose.add(entry.chain);
                entry.chain = null;
                return true;
            } finally {
                entry.lock.unlock();
            }
        }
        return false;
    }

    private void closeEntry(Entry<C> entry) {
        entry.lock.lock();
        try {
            if (entry.chain != null) {
                closeQuietly(entry.chain);
                entry.chain = null;
            }
        } finally {
            entry.lock.unlock();
        }
    }

    private void closeQuietly(C chain) {
        try {
            closer.get().accept(chain);
        } catch (RuntimeException _) {
            // A failed close leaks at most one socket; the chain is unreachable either way.
        }
    }

    /** The key of a cached chain: an agent session's id and the servers it connects through, in connect order. */
    record ChainKey(String sessionId, List<Long> serverIds) {

        ChainKey {
            serverIds = List.copyOf(serverIds);
        }
    }

    /** A borrowed chain; the chain is a snapshot, so a concurrent eviction cannot null it under the holder. */
    static final class CachedChain<C> {

        private final Entry<C> entry;
        private final C chain;

        private CachedChain(Entry<C> entry, C chain) {
            this.entry = entry;
            this.chain = chain;
        }

        C chain() {
            return chain;
        }
    }

    private static final class Entry<C> {

        final ChainKey key;
        final ReentrantLock lock = new ReentrantLock();
        volatile C chain;
        volatile Instant lastUsedAt = Instant.now();
        int inUse;

        Entry(ChainKey key) {
            this.key = key;
        }
    }
}
