package se.rocketscien.mcp.springsshmcpserver.ssh;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import lombok.SneakyThrows;
import org.junit.jupiter.api.Test;

import se.rocketscien.mcp.springsshmcpserver.ssh.SshConnectionCache.ChainKey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for the generic chain cache: single build per key, per-key locking under parallel
 * acquire, rebuild after a failed liveness check, idle sweep that never touches in-use chains,
 * server eviction that closes in-use chains too, and the capacity guards. Chains are strings: the
 * cache must be provable without any SSH involved.
 */
class SshConnectionCacheTest {

    private final List<String> closed = Collections.synchronizedList(new ArrayList<>());

    private SshConnectionCache<String> newCache(Duration idleTtl, int maxPerSession, int maxTotal) {
        SshConnectionCache<String> cache = new SshConnectionCache<>(idleTtl, maxPerSession, maxTotal);
        cache.setCloser(closed::add);
        return cache;
    }

    private static ChainKey key(String sessionId, long... serverIds) {
        return new ChainKey(sessionId, Arrays.stream(serverIds).boxed().toList());
    }

    @Test
    void acquire_builds_once_and_reuses() {
        SshConnectionCache<String> cache = newCache(Duration.ofMinutes(5), 10, 100);
        AtomicInteger builds = new AtomicInteger();

        var first = cache.acquire(key("s", 1L), () -> "chain-" + builds.incrementAndGet(), c -> true);
        cache.release(first);
        var second = cache.acquire(key("s", 1L), () -> "chain-" + builds.incrementAndGet(), c -> true);
        cache.release(second);

        assertThat(builds).hasValue(1);
        assertThat(second.chain()).isSameAs(first.chain());
        assertThat(cache.cachedCount()).isEqualTo(1);
    }

    @SneakyThrows
    @Test
    void parallel_acquire_builds_once() {
        SshConnectionCache<String> cache = newCache(Duration.ofMinutes(5), 10, 100);
        AtomicInteger builds = new AtomicInteger();
        var insideBuilder = new CountDownLatch(1);
        var releaseBuilder = new CountDownLatch(1);

        @SuppressWarnings("unchecked")
        SshConnectionCache.CachedChain<String>[] results = new SshConnectionCache.CachedChain[2];
        var tA = Thread.startVirtualThread(() -> results[0] = cache.acquire(
                key("s", 1L),
                () -> {
                    insideBuilder.countDown();
                    awaitQuietly(releaseBuilder);
                    return "chain-" + builds.incrementAndGet();
                },
                c -> true));
        insideBuilder.await();
        var tB = Thread.startVirtualThread(() -> results[1] = cache.acquire(
                key("s", 1L), () -> "chain-" + builds.incrementAndGet(), c -> true));
        Thread.sleep(50);
        releaseBuilder.countDown();
        tA.join();
        tB.join();

        assertThat(builds).hasValue(1);
        assertThat(results[1].chain()).isSameAs(results[0].chain());
        cache.release(results[0]);
        cache.release(results[1]);
    }

    @SneakyThrows
    private static void awaitQuietly(CountDownLatch latch) {
        latch.await();
    }

    @Test
    void dead_chain_is_rebuilt() {
        SshConnectionCache<String> cache = newCache(Duration.ofMinutes(5), 10, 100);
        AtomicInteger builds = new AtomicInteger();
        var first = cache.acquire(key("s", 1L), () -> "chain-" + builds.incrementAndGet(), c -> true);
        cache.release(first);

        // The liveness check first runs on the second acquire: on the first one the slot is empty.
        // It reports the stored chain dead once, and every later chain alive.
        AtomicInteger aliveChecks = new AtomicInteger();
        Predicate<String> aliveOnce = c -> aliveChecks.incrementAndGet() > 1;

        var second = cache.acquire(key("s", 1L), () -> "chain-" + builds.incrementAndGet(), aliveOnce);
        cache.release(second);
        var third = cache.acquire(key("s", 1L), () -> "chain-" + builds.incrementAndGet(), aliveOnce);
        cache.release(third);

        assertThat(builds).hasValue(2);
        assertThat(third.chain()).isSameAs(second.chain());
        assertThat(closed).containsExactly("chain-1");
    }

    @Test
    void release_then_sweep_closes_idle() {
        SshConnectionCache<String> cache = newCache(Duration.ofSeconds(10), 10, 100);
        var chain = cache.acquire(key("s", 1L), () -> "chain-1", c -> true);
        cache.release(chain);

        int closedCount = cache.sweep(Instant.now().plusSeconds(11));

        assertThat(closedCount).isEqualTo(1);
        assertThat(cache.cachedCount()).isZero();
        assertThat(closed).containsExactly("chain-1");
    }

    @Test
    void sweep_skips_in_use() {
        SshConnectionCache<String> cache = newCache(Duration.ofSeconds(10), 10, 100);
        cache.acquire(key("s", 1L), () -> "chain-1", c -> true);

        assertThat(cache.sweep(Instant.now().plusSeconds(9_999))).isZero();
        assertThat(cache.cachedCount()).isEqualTo(1);
        assertThat(closed).isEmpty();
    }

    @Test
    void evict_server_closes_in_use_too() {
        SshConnectionCache<String> cache = newCache(Duration.ofMinutes(5), 10, 100);
        var chain = cache.acquire(key("s", 1L, 2L), () -> "chain-1", c -> true);

        cache.evictServer(2L);

        assertThat(cache.cachedCount()).isZero();
        assertThat(closed).containsExactly("chain-1");
        cache.release(chain);
    }

    @SneakyThrows
    @Test
    void per_session_cap_evicts_oldest_idle() {
        SshConnectionCache<String> cache = newCache(Duration.ofMinutes(5), 2, 100);

        cache.release(cache.acquire(key("s", 1L), () -> "chain-1", c -> true));
        Thread.sleep(5);
        cache.release(cache.acquire(key("s", 2L), () -> "chain-2", c -> true));
        Thread.sleep(5);
        var third = cache.acquire(key("s", 3L), () -> "chain-3", c -> true);
        cache.release(third);

        assertThat(closed).containsExactly("chain-1");
        assertThat(cache.cachedCount()).isEqualTo(2);
    }

    @Test
    void total_cap_error_when_all_in_use() {
        SshConnectionCache<String> cache = newCache(Duration.ofMinutes(5), 10, 1);
        cache.acquire(key("s", 1L), () -> "chain-1", c -> true);

        assertThatThrownBy(() -> cache.acquire(key("s", 2L), () -> "chain-2", c -> true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("connection cache is full");
    }

    @SneakyThrows
    @Test
    void capacity_guard_never_evicts_a_chain_being_built() {
        // Two sessions, a global cap of one. Session s1 is mid-build (builder parked); session s2 needs
        // room and must not be able to close the in-flight chain of s1 while it is still being built.
        SshConnectionCache<String> cache = newCache(Duration.ofMinutes(5), 10, 1);
        AtomicInteger builds = new AtomicInteger();
        var inBuilder = new CountDownLatch(1);
        var leaveBuilder = new CountDownLatch(1);

        var s1 = Thread.startVirtualThread(() -> cache.acquire(
                key("s1", 1L),
                () -> {
                    builds.incrementAndGet();
                    inBuilder.countDown();
                    awaitQuietly(leaveBuilder);
                    return "s1-chain";
                },
                c -> true));
        inBuilder.await();

        // s2 must fail with the cache-full error, never evict the in-flight s1 build.
        assertThatThrownBy(() -> cache.acquire(key("s2", 2L), () -> "s2-chain", c -> true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("connection cache is full");
        assertThat(closed).isEmpty();

        leaveBuilder.countDown();
        s1.join();
    }

    @SneakyThrows
    @Test
    void concurrent_acquire_sweep_and_evict_do_not_deadlock() {
        SshConnectionCache<String> cache = newCache(Duration.ofMillis(1), 4, 8);
        AtomicInteger builds = new AtomicInteger();
        // The closer parks briefly, widening the window where one thread holds the capacity lock while
        // closing, which is where the entry-lock / capacity-lock inversion used to hang.
        cache.setCloser(chain -> {
            closed.add(chain);
            try {
                Thread.sleep(1);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });

        var deadline = System.currentTimeMillis() + 15_000;
        var errors = Collections.synchronizedList(new ArrayList<Throwable>());
        var threads = new ArrayList<Thread>();
        for (int i = 0; i < 8; i++) {
            int worker = i;
            var t = Thread.startVirtualThread(() -> {
                try {
                    for (int n = 0; n < 200; n++) {
                        int attempt = n;
                        var k = key("s" + (worker % 3), (n % 5) + 1L);
                        if (worker % 4 == 3) {
                            cache.evictServer((long) (n % 5) + 1);
                        } else {
                            try {
                                var borrowed = cache.acquire(k, () -> "c" + builds.incrementAndGet(), c -> attempt % 7 != 0);
                                cache.release(borrowed);
                            } catch (IllegalStateException full) {
                                // The only legal rejection under contention: everything in use and no room.
                                assertThat(full).hasMessageContaining("connection cache is full");
                            }
                        }
                        if (worker % 5 == 0) {
                            cache.sweep(Instant.now().plusSeconds(2));
                        }
                        if (System.currentTimeMillis() > deadline) {
                            throw new IllegalStateException("possible deadlock");
                        }
                    }
                } catch (Throwable ex) {
                    errors.add(ex);
                }
            });
            threads.add(t);
        }
        for (Thread t : threads) {
            t.join(30_000);
            assertThat(t.isAlive()).as("worker finished").isFalse();
        }
        assertThat(errors).isEmpty();
    }
}
