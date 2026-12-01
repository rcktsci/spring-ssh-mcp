# SSH Connection Cache Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Cache live SSH chains per (sessionId, server chain) in `SshService` so sequential and parallel `execute` calls of one agent session reuse one connection build instead of paying TCP + KEX + auth (OTP included) per command.

**Architecture:** A generic, concurrency-safe cache `SshConnectionCache<C>` holds chains under a `ChainKey`; `SshService` builds chains (existing `executeChain` logic) and hands them to the cache, executing commands outside the per-entry lock (SSHJ multiplexes sessions on one transport). `ServerManagementService` evicts chains on server change. Idle sweep via `@Scheduled`, close-all via `@PreDestroy`.

**Tech Stack:** Java 25, Spring Boot 4.2, SSHJ 0.41.2, JUnit 5 + AssertJ, Testcontainers SSH server for e2e (existing `BaseCallToolTest` stack).

**Spec:** `docs/superpowers/specs/2026-12-01-ssh-connection-cache-design.md`

## Global Constraints

- SSHJ: multiple `Session`s over one connection are supported; `SSHClient.isConnected()` covers socket + transport; keepalive via `client.getConnection().getKeepAlive().setKeepAliveInterval(int)` / `setMaxAliveCount(int)`.
- Cache key = `sessionId` + ordered server entity ids; token id is NOT part of the key (authorization runs before borrow, see spec Security decision).
- Never evict an in-use entry for capacity or idle reasons; server-change eviction closes even in-use entries.
- Per-session cap 10, global cap 100, idle TTL 5m, keepalive interval 30s / maxAliveCount 5, sweep interval 60s — all overridable under `ssh.connection-cache.*`.
- Existing behavior unchanged: payload guard, env vars, history, OTP flows, error messages.

## Review Focus

- Dead transport sitting in the cache: the next command must still succeed via a rebuild, not keep hitting the corpse.
- Two parallel commands, same session and host: exactly one connection build, both commands complete with correct output.
- Admin edits credentials of a server mid-session: the next command must not travel the stale chain.
- Idle sweep racing an executing command: in-use chains survive the sweep.
- Session opens more distinct target chains than the cap: oldest idle evicted, in-use kept, clear error when nothing is evictable.

---

### Task 1: `SshConnectionCache<C>` generic cache (no Spring, no SSH)

**Files:**
- Create: `src/main/java/se/rocketscien/mcp/springsshmcpserver/ssh/SshConnectionCache.java`
- Create: `src/test/java/se/rocketscien/mcp/springsshmcpserver/ssh/SshConnectionCacheTest.java`

**Interfaces:**
- Consumes: nothing (pure class, plain JUnit, no Spring context).
- Produces (used by Task 2):
  - `record ChainKey(String sessionId, List<Long> serverIds)` — ids in connect order.
  - `class SshConnectionCache<C>` with constructor
    `SshConnectionCache(Duration idleTtl, int maxPerSession, int maxTotal)` and methods:
  - `CachedChain<C> acquire(ChainKey key, Supplier<C> builder, Predicate<C> alive)` — returns a live chain wrapped with its key, building under a per-key lock with double-check; `alive.test(chain)==false` invalidates and rebuilds. `inUse` is incremented on acquire; the caller must call `void release(CachedChain<C> chain)` in a `finally`. On execution failure the caller calls `void invalidate(ChainKey key)`. `CachedChain` is a record `(ChainKey key, C chain)` with a package-private back-reference to its owning `Entry`.
  - `void invalidate(ChainKey key)` — remove and close (close = registered closer).
  - `void evictServer(Long serverId)` — remove+close every entry whose `key.serverIds()` contains the id, in-use included.
  - `int sweep(Instant now)` — close+remove idle (`inUse == 0`, older than TTL) entries; returns count closed.
  - `void closeAll()` — close and clear everything.
  - `void setCloser(Consumer<C> closer)` — how to close a chain (used for test observation too).
  - `int cachedCount()` — number of stored chains (observability).

Unit tests use `C = String` sentinels with a recording closer and a counting builder; no SSHClient involved.

- [ ] **Step 1: Write failing unit tests** in `SshConnectionCacheTest.java` covering (each a separate `@Test`):
  - `acquire_builds_once_and_reuses`: two acquires of the same key → builder called once, `cachedCount()==1`.
  - `parallel_acquire_builds_once`: two threads enter `acquire` for one key simultaneously (builder blocks on a `CountDownLatch` until both threads are inside `acquire`, released by the test) → builder called once, both get the same instance.
  - `dead_chain_is_rebuilt`: stored chain, `alive` predicate returns false on first call true on the second → builder called twice, closer saw the dead chain once.
  - `release_then_sweep_closes_idle`: sweep at `now + idleTtl + 1s` closes the released chain (`cachedCount()==0`, closer recorded it).
  - `sweep_skips_in_use`: acquire without release → `sweep` returns 0, chain still cached.
  - `evict_server_closes_in_use_too`: acquire chain for key `[1,2]` (in use), `evictServer(2L)` → closer recorded it, `cachedCount()==0`.
  - `per_session_cap_evicts_oldest_idle`: `maxPerSession=2`, acquire k1, k2, then k3 (same sessionId) → k1 closed, k2 and k3 cached.
  - `total_cap_error_when_all_in_use`: `maxTotal=1`, entry acquired (in use), second key → `acquire` throws `IllegalStateException` with message containing `connection cache is full`.

- [ ] **Step 2: Run to verify they fail**
  Run: `mvn -Dtest=SshConnectionCacheTest test` (from repo root).
  Expected: compilation failure, `SshConnectionCache` does not exist.

- [ ] **Step 3: Implement `SshConnectionCache`** in the ssh package.
  `ConcurrentHashMap<ChainKey, Entry<C>>`; `Entry` holds `final ReentrantLock lock`, `volatile CachedChain<C> chain` (`chain` + `Instant lastUsedAt`), `int inUse` guarded by the lock. `acquire`: `computeIfAbsent` (no I/O under the bin), then `entry.lock`: double-check `chain != null && alive.test(chain)` → `inUse++`, update `lastUsedAt`, unlock, return; else `entry.lock`: rebuild via `builder.get()` under the entry lock (double-check first), store, `inUse++`. Enforce caps before insert (evict oldest idle in the same sessionId, then oldest idle globally; throw when nothing is evictable). `release`: lock, `inUse--`, `lastUsedAt = now`, unlock. Keep `alive.test` outside the lock for the fast borrow path only if safe — simplest correct version: validate under the entry lock, this serializes only borrow/return, not execution.

- [ ] **Step 4: Run to verify pass**
  Run: `mvn -Dtest=SshConnectionCacheTest test`. Expected: all 8 tests PASS.

- [ ] **Step 5: Commit**
  `git add src/main/java/.../ssh/SshConnectionCache.java src/test/java/.../ssh/SshConnectionCacheTest.java && git commit -m "feat: add concurrency-safe ssh chain cache"`

---

### Task 2: Wire the cache into `SshService` + properties + scheduling

**Files:**
- Create: `src/main/java/se/rocketscien/mcp/springsshmcpserver/config/SshConnectionCacheProperties.java`
- Modify: `src/main/java/se/rocketscien/mcp/springsshmcpserver/ssh/SshService.java`
- Modify: `src/main/java/se/rocketscien/mcp/springsshmcpserver/SshMcpApplication.java`
- Modify: `src/main/resources/application.yml` (add `ssh.connection-cache` block)
- Test: `src/test/java/se/rocketscien/mcp/springsshmcpserver/tests/tools/ExecuteTest.java` (strengthen the two reuse tests, add cache tests)

**Interfaces:**
- Consumes: `SshConnectionCache` from Task 1.
- Produces: `SshService.executeCommand(List<ServerEntity> chain, String command, int timeoutSeconds, Map<String,String> env, String sessionId)` — sessionId added as the last parameter; `long chainBuildCount()` and `int cachedChainCount()` public on `SshService` (observability for e2e tests); `void evictServer(Long serverId)` public, delegates to the cache; `void shutdown()` annotated `@PreDestroy` closes all cached chains.
- `record SshConnectionCacheProperties(Duration idleTtl, Duration keepAliveInterval, int maxChainsPerSession, int maxChainsTotal, Duration sweepInterval)` with `@ConfigurationProperties(prefix = "ssh.connection-cache")`; defaults 5m / 30s / 10 / 100 / 60s set both in the record's canonical constructor (null → default) and in `application.yml`.

- [ ] **Step 1: Strengthen/write failing e2e tests** in `ExecuteTest.java` (autowire `SshService sshService` in the test class via `@Autowired`):
  - `same_session_id_reuses_connection` (exists, asserts only output today): add `assertThat(sshService.chainBuildCount()).isEqualTo(1);`.
  - `different_session_ids_different_connections` (exists, asserts only output today): add `assertThat(sshService.chainBuildCount()).isEqualTo(2);` — the only test that catches a missing `sessionId` in the cache key.
  - New `parallel_commands_of_one_session_build_connection_once`: `addServerConnection("test-ssh")`, run two `echo` commands of sessionId `parallel-session` concurrently on virtual threads (`Thread.startVirtualThread` + join), assert both exit 0 with correct stdout and `chainBuildCount()==1`.
  - New `command_after_timeout_still_works`: execute `sleep 5` with timeout 1 (`timed_out==true`), then `echo ok` with the same sessionId → stdout `ok`, `chainBuildCount()==1` (the timeout closed only the `Session`, the transport was reused).

- [ ] **Step 2: Run to verify they fail**
  Run: `mvn -Dtest=ExecuteTest test`. Expected: FAIL — `executeCommand` has no sessionId param yet / counters missing (compile error counts; commit only after green).

- [ ] **Step 3: Implement**
  - `SshService`: keep `@RequiredArgsConstructor`; add fields `private final SshConnectionCacheProperties props;`, `private final AtomicLong buildCount = new AtomicLong();`, and `private SshConnectionCache<List<SSHClient>> cache;` (non-final, built in `@PostConstruct`: `new SshConnectionCache<>(props.idleTtl(), props.maxChainsPerSession(), props.maxChainsTotal())` followed by `cache.setCloser(clients -> clients.forEach(SshService::closeQuietly))`).
  - `executeCommand(..., String sessionId)`: after the payload guard, build `ChainKey(sessionId, serverIds in chain order)`, `var cached = cache.acquire(key, () -> buildChain(chain), this::isAlive)`, run `executeInternal(cached.get(cached.size()-1), ...)`, `finally cache.release(cached)`; on `IOException` (the existing SSH I/O branch) call `cache.invalidate(key)` before rethrowing.
  - `buildChain(List<ServerEntity> chain) throws IOException`: today's `executeChain` body minus the `finally`-close; on any exception close everything built so far and rethrow; after auth, enable keepalive on each client: `client.getConnection().getKeepAlive().setKeepAliveInterval((int) props.keepAliveInterval().toSeconds())` and `setMaxAliveCount(5)`; `buildCount.incrementAndGet()`.
  - `isAlive(List<SSHClient> clients)`: all `isConnected()`.
  - `evictServer(Long serverId)` → `cache.evictServer(serverId)`; `shutdown()` → `cache.closeAll()`.
  - Sweep: `@Scheduled(fixedDelayString = "${ssh.connection-cache.sweep-interval:60s}") public void sweepIdleChains() { cache.sweep(Instant.now()); }`.
  - `SshMcpApplication`: add `@EnableScheduling` and `@EnableConfigurationProperties(SshConnectionCacheProperties.class)`.
  - `application.yml`: add the five properties with defaults under `ssh.connection-cache` (kebab-case: `idle-ttl`, `keep-alive-interval`, `max-chains-per-session`, `max-chains-total`, `sweep-interval`).
  - Update callers: `ServerManagementService.execute` passes `sessionId` to `sshService.executeCommand(...)`.

- [ ] **Step 4: Run tests**
  Run: `mvn -Dtest=ExecuteTest test`. Expected: all PASS, including the pre-existing tests (timeout, jump host, OTP unaffected — OTP test `ExecuteOtpTest` must still pass: `mvn -Dtest=ExecuteOtpTest test`).

- [ ] **Step 5: Commit**
  `git add -A && git commit -m "feat: reuse cached ssh connections per session in execute"`

---

### Task 3: Eviction hooks in `ServerManagementService` + idle sweep e2e

**Files:**
- Modify: `src/main/java/se/rocketscien/mcp/springsshmcpserver/service/ServerManagementService.java`
- Create: `src/test/java/se/rocketscien/mcp/springsshmcpserver/tests/tools/ExecuteCacheTest.java`

**Interfaces:**
- Consumes: `SshService.evictServer(Long)` from Task 2.
- Produces: no new public API (hooks only).

- [ ] **Step 1: Write failing e2e tests** in `ExecuteCacheTest extends BaseCallToolTest` (autowire `SshService sshService` and `ServerManagementService serverManagementService`):
  - `update_evicts_chain`: execute once (buildCount 1), then `serverManagementService.updateServer(server.getId(), null, SSH_CONTAINER.getHost(), SSH_CONTAINER.getMappedPort(22), null, null, null, null, null, null)` (host/port re-set to the same values, so auth is untouched and only the eviction hook is under test), execute again → buildCount 2, stdout correct.
  - Nested idle-sweep test class `@SpringBootTest(properties = "ssh.connection-cache.idle-ttl=0")` extends `BaseCallToolTest`; no sleep and no waiting for the scheduler: execute one command (`cachedChainCount()==1`), call `sshService.sweepIdleChains()` directly, assert `cachedChainCount()==0`; then another execute succeeds with buildCount 2. (The `@Scheduled` wiring itself is verified on review; the sweep logic is proven in Task 1 units.)
  - The other three eviction hooks (add-overwrite, remove, rename) call the same `evictQuietly(server)` as `updateServer` and need no separate e2e: the eviction itself is proven in Task 1 units (`evict_server_closes_in_use_too`), the hook lines are one-liners visible on review.

- [ ] **Step 2: Run to verify they fail**
  Run: `mvn -Dtest=ExecuteCacheTest test`. Expected: FAIL — update/remove do not evict yet, buildCount stays 1.

- [ ] **Step 3: Implement hooks**: in `addServer` (overwrite branch), `updateServer`, `removeServer`, `renameServer`, after the repository save/delete call `sshService.evictServer(server.getId())`. One-line comment on each call site is not needed (self-evident); the "why" comment goes once on a private helper `evictQuietly(ServerEntity server)` if you extract one — extract it, four call sites justify it.

- [ ] **Step 4: Run the full suite**
  Run: `mvn test`. Expected: PASS (whole suite, including Task 1/2 tests).

- [ ] **Step 5: Commit**
  `git add -A && git commit -m "feat: evict cached ssh chains when a server changes"`

---

**Not in this plan (declared in spec as non-goals):** cross-sessionId sharing, shared jump hops, token-scoped keys, UI config.
