# SSH connection cache and reuse

Date: 2026-12-01
Status: approved by the project owner in conversation (delegated the decisions to the implementer)

## Intent

An MCP agent runs many `execute` calls in one conversation under one `sessionId`
(the usage skill mandates a constant sessionId). Today `SshService.executeChain`
opens a fresh `SSHClient` per hop on every call and closes everything in `finally`:
every command pays TCP + KEX + auth (OTP included) and jump-host tunnelling again.
The feature: cache live SSH chains, reuse them across commands of the same session,
close them on idle timeout, server change, or death. No races when several agents,
several sessions, or parallel commands of one session hit the same host.

## Goals

- One connection build per (sessionId, chain) instead of one per command.
- Auth (password/key/OTP) happens once per session, not per command.
- Correct under concurrency: parallel commands, same session or different sessions.
- No stale credentials: changing or deleting a server evicts its cached chains.
- Bounded resources: per-session and global caps, idle TTL, cleanup on shutdown.

## Non-goals

- Sharing connections across different sessionIds (isolation by design).
- Sharing jump hops between chains of the same session (whole chain cached per target).
- Per-token isolation (see security decision).
- Config UI; two properties in `application.yml` are enough.

## Constraints

- SSHJ 0.41.2: multiple `Session`s over one connection are supported (official FAQ);
  `SSHClient.isConnected()` = socket connected AND transport running; built-in
  keepalive (`keepalive@openssh.com` global request, disconnect after
  `maxAliveCount` missed).
- Java 25, Spring Boot 4.2; no scheduling enabled today (`@EnableScheduling` absent).
- Existing tests drive everything through MCP tools against a Testcontainers SSH
  server; two reuse tests exist already with weak assertions.
- `sessionId` is client-supplied and not authenticated.

## Approaches considered

1. **Per-sessionId cache of whole chains (chosen).** Key = sessionId + ordered server
   ids. Matches the project contract that sessionId is constant per agent conversation;
   keeps isolation; jump tunnels stay simple because the chain is one unit.
2. Shared pool keyed by server only (ControlMaster style). Maximum saving, but mixes
   agents' traffic on one transport and needs hop-level refcounting for tunnels. The
   project's sessionId contract argues against it.
3. No cache, rely on external `ssh -o ControlMaster` (not applicable, SSHJ is embedded).

## Design

### Cache structure (new, inside `SshService`)

```
ConcurrentHashMap<ChainKey, Entry>
record ChainKey(String sessionId, List<Long> serverIdsInConnectOrder)
class Entry {
    final ReentrantLock lock;
    volatile CachedChain chain;      // List<SSHClient> in connect order + lastUsedAt
    int inUse;                       // guarded by lock
}
```

- `computeIfAbsent` creates an empty `Entry` only (no I/O under the map bin).
- Build/reuse happens under `entry.lock` with a double-check of `entry.chain`.
- Execution (`executeInternal`) runs on the snapshot outside `entry.lock` so one slow
  command never blocks siblings; SSHJ multiplexes concurrent sessions on the transport.

### Borrow path

1. `entry = cache.computeIfAbsent(key, ...)`.
2. `entry.lock`: validate chain (`!= null`, all clients `isConnected()`, idle age);
   dead → close quietly, drop, rebuild like today's `executeChain` (one client per hop,
   keepalive enabled on each), store, bump build counter.
3. `inUse++`, release lock, run the command, `inUse--` under lock in `finally`.
4. If execution fails with a transport error (`IOException` from the current code's
   SSH I/O branch), invalidate the chain (close quietly, `chain = null`) so the next
   borrow rebuilds instead of every command hitting the corpse.

### Keepalive

On client creation: `getConnection().getKeepAlive().setKeepAliveInterval(30)`,
`setMaxAliveCount(5)`. Keeps NAT alive and makes `isConnected()` truthful.

### Eviction

- Idle sweep: `@Scheduled(fixedDelay = 60_000)` closes and removes entries idle beyond
  TTL with `inUse == 0` (checked under `entry.lock`). `@EnableScheduling` added.
- `@PreDestroy` closes everything.
- Caps: per-sessionId max 10 chains, global max 100; over cap evict the oldest idle
  (`inUse == 0`), never evict an in-use entry to make room; if nothing is evictable,
  fail the build with a clear error.
- Server change: `ServerManagementService.addServer(overwrite)`, `updateServer`,
  `removeServer`, `renameServer` call `sshService.evictServer(serverId)`, which removes
  every chain containing that id and closes it immediately, `inUse` ignored (security:
  stale credentials must not keep flowing; an in-flight command may die, that is the
  admin's edit intent).

### Configuration

```yaml
ssh:
  connection-cache:
    idle-ttl: 5m          # Duration
    keep-alive-interval: 30s
    max-chains-per-session: 10
    max-chains-total: 100
```

Defaults as above; a `@ConfigurationProperties` record.

### Security decision

Cache key does not include the access token. Authorization stays where it is
(`requireRole` + `canExecuteOnServer` before the call). A foreign token guessing a
sessionId cannot execute on a server it is not allowed on, and for an allowed server
the transport carries that server's own credentials anyway, so sharing the physical
connection grants nothing new.

### Test seams

Package-private `long chainBuildCount()` and `int cachedChainCount()` on `SshService`
(observable via the Spring context in tests), incremented/cleared only by the cache code.

## Left to the builder

- Exact log lines (keep the current "Connecting/Tunnelling" style; add "Reusing
  cached connection to ...").
- Naming of the config record and sweep internals.
