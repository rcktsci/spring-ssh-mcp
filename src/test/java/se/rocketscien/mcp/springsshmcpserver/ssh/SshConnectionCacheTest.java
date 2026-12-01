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
}
