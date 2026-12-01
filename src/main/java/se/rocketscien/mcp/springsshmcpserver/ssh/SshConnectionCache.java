package se.rocketscien.mcp.springsshmcpserver.ssh;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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
 * <p>The capacity guards ({@code maxPerSession}, {@code maxTotal}) evict the oldest idle chain when a new
 * one does not fit, and reject the build when nothing is evictable: they bound live sockets, not exact
 * accounting, so the guard runs under a single lock of its own and may let two racing builds both pass.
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
            return new CachedChain<>(entry);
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

    /** Drops one chain, e.g. after an execution failed on it, so the next acquire rebuilds. */
    void invalidate(ChainKey key) {
        Entry<C> entry = entries.remove(key);
        if (entry != null) {
            closeEntry(entry);
        }
    }

    /** Drops every chain routed through {@code serverId}, in-use included: its credentials may be stale. */
    void evictServer(Long serverId) {
        entries.keySet().removeIf(key -> key.serverIds().contains(serverId) && closeEntry(entries.get(key)));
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
                if (expired) {
                    entries.remove(mapEntry.getKey(), entry);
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
        for (ChainKey key : List.copyOf(entries.keySet())) {
            invalidate(key);
        }
    }

    int cachedCount() {
        return (int) entries.values().stream().filter(entry -> entry.chain != null).count();
    }

    /**
     * Must be called with the entry lock held, before the build that needs room.
     */
    private void makeRoom(ChainKey key) {
        synchronized (capacityLock) {
            if (countChains(e -> e.getKey().sessionId().equals(key.sessionId())) >= maxPerSession) {
                evictOldestIdle(e -> e.getKey().sessionId().equals(key.sessionId()));
            }
            if (countChains(e -> true) >= maxTotal) {
                evictOldestIdle(e -> true);
                if (countChains(e -> true) >= maxTotal) {
                    throw new IllegalStateException(
                            "SSH connection cache is full (" + maxTotal + " chains) and no idle chain can be evicted");
                }
            }
        }
    }

    private int countChains(Predicate<Map.Entry<ChainKey, Entry<C>>> filter) {
        return (int) entries.entrySet().stream()
                .filter(filter)
                .filter(e -> e.getValue().chain != null)
                .count();
    }

    private void evictOldestIdle(Predicate<Map.Entry<ChainKey, Entry<C>>> filter) {
        entries.entrySet().stream()
                .filter(filter)
                .filter(e -> {
                    Entry<C> entry = e.getValue();
                    return entry.chain != null && entry.inUse == 0;
                })
                .min((a, b) -> a.getValue().lastUsedAt.compareTo(b.getValue().lastUsedAt))
                .ifPresent(oldest -> {
                    entries.remove(oldest.getKey(), oldest.getValue());
                    closeEntry(oldest.getValue());
                });
    }

    /** Always returns true so it fits {@link Map#removeIf}; closing under the lock is the side effect. */
    private boolean closeEntry(Entry<C> entry) {
        entry.lock.lock();
        try {
            if (entry.chain != null) {
                closeQuietly(entry.chain);
                entry.chain = null;
            }
        } finally {
            entry.lock.unlock();
        }
        return true;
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

    /** A borrowed chain; pass it back to {@link #release} when execution is done. */
    static final class CachedChain<C> {

        private final Entry<C> entry;

        private CachedChain(Entry<C> entry) {
            this.entry = entry;
        }

        ChainKey key() {
            return entry.key;
        }

        C chain() {
            return entry.chain;
        }
    }

    private static final class Entry<C> {

        final ChainKey key;
        final ReentrantLock lock = new ReentrantLock();
        C chain;
        Instant lastUsedAt = Instant.now();
        int inUse;

        Entry(ChainKey key) {
            this.key = key;
        }
    }
}
