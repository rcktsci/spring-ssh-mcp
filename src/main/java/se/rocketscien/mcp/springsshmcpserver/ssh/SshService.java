package se.rocketscien.mcp.springsshmcpserver.ssh;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import net.schmizz.keepalive.KeepAliveProvider;
import net.schmizz.keepalive.KeepAliveRunner;
import net.schmizz.sshj.DefaultConfig;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.connection.channel.direct.Session;
import net.schmizz.sshj.transport.verification.PromiscuousVerifier;
import net.schmizz.sshj.userauth.UserAuthException;
import net.schmizz.sshj.userauth.keyprovider.KeyProvider;
import net.schmizz.sshj.userauth.method.AuthKeyboardInteractive;
import net.schmizz.sshj.userauth.method.AuthMethod;
import net.schmizz.sshj.userauth.method.AuthPassword;
import net.schmizz.sshj.userauth.method.AuthPublickey;
import net.schmizz.sshj.userauth.password.PasswordFinder;
import net.schmizz.sshj.userauth.password.Resource;
import org.jspecify.annotations.NonNull;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import se.rocketscien.mcp.springsshmcpserver.config.SshConnectionCacheProperties;
import se.rocketscien.mcp.springsshmcpserver.domain.ServerEntity;
import se.rocketscien.mcp.springsshmcpserver.service.SecretEncryptionService;
import se.rocketscien.mcp.springsshmcpserver.ssh.SshConnectionCache.CachedChain;
import se.rocketscien.mcp.springsshmcpserver.ssh.SshConnectionCache.ChainKey;

@Service
@Slf4j
@RequiredArgsConstructor
public class SshService {

    private static final int KEEP_ALIVE_MISSED_BEFORE_DISCONNECT = 5;

    /**
     * How long the TCP connect to a hop may take. Without it a black-holed host keeps the connection attempt
     * (and the cache entry it holds) waiting on the operating system, and an administrator's eviction waits
     * with it. The timeout covers the direct connect to the first hop; the tunnel hop is opened over an
     * established transport and is not bounded by it.
     */
    private static final int CONNECT_TIMEOUT_MILLIS = 30_000;

    private final SecretEncryptionService encryptionService;
    private final SshConnectionCacheProperties cacheProperties;

    private final AtomicLong chainBuildCount = new AtomicLong();
    private SshConnectionCache<List<SSHClient>> connectionCache;

    @PostConstruct
    void initConnectionCache() {
        connectionCache = new SshConnectionCache<>(cacheProperties.idleTtl(),
                                                   cacheProperties.maxChainsPerSession(),
                                                   cacheProperties.maxChainsTotal());
        connectionCache.setCloser(clients -> clients.forEach(SshService::closeQuietly));
    }

    public record SshExecutionResult(String stdout, int exitCode, boolean timedOut) {
    }

    /**
     * Runs {@code command} on {@code target}, reached through {@code chain}. The chain holds every server the
     * connection passes through, in connect order, with the target last; a single entry is a direct connection.
     * Each hop is a separate SSH connection authenticated with that server's own credentials.
     *
     * <p>Connections are cached per {@code sessionId} and chain, so consecutive commands of one agent session
     * reuse one connection build; a chain that failed liveness or died mid-flight is rebuilt on the next call.
     *
     * @param epochsAtRead the server configuration epochs as of the moment the caller read the chain. When an
     *                     epoch moves while the chain is being built, the chain authenticated with credentials
     *                     that no longer exist: it is closed instead of cached.
     */
    public SshExecutionResult executeCommand(List<ServerEntity> chain, String command, int timeoutSeconds,
                                             Map<String, String> environmentVariables, String sessionId,
                                             Map<Long, Long> epochsAtRead) {
        String effectiveCommand = withEnvironmentVariables(command, environmentVariables);
        ensurePayloadFits(effectiveCommand);

        var target = chain.get(chain.size() - 1);
        var host = target.getHost();
        var port = target.getPort();
        int envCount = environmentVariables == null ? 0 : environmentVariables.size();
        log.info("Executing command on {}:{} as {} through {} ({} env var(s)): '{}'", host, port, target.getUsername(),
                 chain.size() == 1 ? "a direct connection" : (chain.size() - 1) + " jump host(s)", envCount,
                 abbreviate(command));

        var key = new ChainKey(sessionId, chain.stream().map(ServerEntity::getId).toList());
        var built = new AtomicBoolean();
        CachedChain<List<SSHClient>> borrowed = null;
        try {
            borrowed = connectionCache.acquire(key, () -> {
                built.set(true);
                return buildChain(chain);
            }, SshService::isAlive, epochsAtRead);
            if (!built.get()) {
                log.info("Reusing cached connection chain to {}:{}", host, port);
            }
            var clients = borrowed.chain();
            return executeInternal(clients.get(clients.size() - 1), effectiveCommand, timeoutSeconds);
        } catch (ChainBuildException ex) {
            // The builder failed: nothing was borrowed, the entry keeps its empty slot for the next attempt.
            Throwable cause = ex.getCause();
            log.error("SSH I/O failure on {}:{} - {}", host, port, describe(cause), cause);
            throw new RuntimeException("SSH connection error (connection lost or channel rejected): "
                    + describe(cause), ex);
        } catch (SshConnectionCache.StaleConfigException ex) {
            // The chain was built against a configuration that no longer exists; it was closed instead of
            // cached. The command did not run, so the agent retries with the new configuration.
            log.warn("SSH server configuration changed while connecting to {}:{} - the command was not executed",
                     host, port);
            throw new RuntimeException("SSH server configuration changed while connecting, retry the command", ex);
        } catch (Exception ex) {
            if (borrowed != null) {
                connectionCache.invalidate(borrowed);
            }
            // executeInternal throws IOException sneakily; a lost transport is the connection-error branch.
            if (ex instanceof IOException) {
                log.error("SSH I/O failure on {}:{} - {}", host, port, describe(ex), ex);
                throw new RuntimeException("SSH connection error (connection lost or channel rejected): "
                        + describe(ex), ex);
            }
            log.error("SSH execution failed on {}:{} - {}", host, port, describe(ex), ex);
            throw new RuntimeException("SSH execution failed: " + describe(ex), ex);
        } finally {
            if (borrowed != null) {
                connectionCache.release(borrowed);
            }
        }
    }

    /**
     * Opens one connection per hop and authenticates each, newest last. On any failure the partial chain is
     * closed here, so a chain handed to the cache is always complete and no socket leaks on a mid-chain
     * failure (a refused hop, a rejected key, an undecryptable secret). A hop that cannot be reached or
     * authenticated is reported as {@link ChainBuildException} carrying the original {@link IOException}.
     */
    private List<SSHClient> buildChain(List<ServerEntity> chain) {
        var clients = new ArrayList<SSHClient>(chain.size());
        try {
            SSHClient previous = null;
            for (ServerEntity hop : chain) {
                SSHClient client = newClient(cacheProperties.keepAliveInterval().toSeconds());
                clients.add(client);
                if (previous == null) {
                    log.info("Connecting to {}:{} as {}", hop.getHost(), hop.getPort(), hop.getUsername());
                    client.connect(hop.getHost(), hop.getPort());
                } else {
                    log.info("Tunnelling to {}:{} as {}", hop.getHost(), hop.getPort(), hop.getUsername());
                    client.connectVia(previous.newDirectConnection(hop.getHost(), hop.getPort()));
                }
                log.info("Connected successfully to {}:{}", hop.getHost(), hop.getPort());
                authenticate(client, hop);
                previous = client;
            }
            chainBuildCount.incrementAndGet();
            return clients;
        } catch (IOException ex) {
            clients.forEach(SshService::closeQuietly);
            throw new ChainBuildException(ex);
        } catch (RuntimeException | Error ex) {
            clients.forEach(SshService::closeQuietly);
            throw ex;
        }
    }

    private static final class ChainBuildException extends RuntimeException {

        ChainBuildException(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    private static boolean isAlive(List<SSHClient> clients) {
        return clients.stream().allMatch(SSHClient::isConnected);
    }

    /** Total number of connection chains this service built (hits and rebuilds alike); observability seam. */
    public long chainBuildCount() {
        return chainBuildCount.get();
    }

    /**
     * The configuration epochs of the servers, to be read before the servers themselves: a chain built
     * from entities that were read before an edit must not outlive that edit.
     */
    public Map<Long, Long> epochSnapshot() {
        return connectionCache.epochSnapshot();
    }

    public int cachedChainCount() {
        return connectionCache.cachedCount();
    }

    /** Drops every cached chain routed through {@code serverId}: its credentials may be stale. */
    public void evictServer(Long serverId) {
        connectionCache.evictServer(serverId);
    }

    @Scheduled(fixedDelayString = "${ssh.connection-cache.sweep-interval:60s}")
    public void sweepIdleChains() {
        int closedCount = connectionCache.sweep(Instant.now());
        if (closedCount > 0) {
            log.info("Closed {} idle cached SSH chain(s)", closedCount);
        }
    }

    @PreDestroy
    void shutdown() {
        connectionCache.closeAll();
    }

    /**
     * The keep-alive thread is started by {@code SSHClient.onConnect()} only if the interval is set before
     * {@code connect}, so it is configured here, and the {@link KeepAliveProvider#KEEP_ALIVE} provider is
     * chosen because only its {@code keepalive@openssh.com} runner honours {@code maxAliveCount}.
     */
    private static SSHClient newClient(long keepAliveIntervalSeconds) {
        DefaultConfig config = new DefaultConfig();
        config.setKeepAliveProvider(KeepAliveProvider.KEEP_ALIVE);
        SSHClient client = new SSHClient(config);
        client.addHostKeyVerifier(new PromiscuousVerifier());
        client.setConnectTimeout(CONNECT_TIMEOUT_MILLIS);
        var keepAlive = client.getConnection().getKeepAlive();
        keepAlive.setKeepAliveInterval((int) keepAliveIntervalSeconds);
        if (keepAlive instanceof KeepAliveRunner runner) {
            runner.setMaxAliveCount(KEEP_ALIVE_MISSED_BEFORE_DISCONNECT);
        }
        return client;
    }

    /** Closing a jump host reports the same errors as a failed command, so they are logged and dropped. */
    private static void closeQuietly(SSHClient client) {
        try {
            client.close();
        } catch (IOException ex) {
            log.warn("Error while closing an SSH connection: {}", describe(ex));
        }
    }

    private void authenticate(SSHClient sshClient, ServerEntity server) throws IOException {
        if (server.getTotpSecret() == null) {
            authenticateLegacy(sshClient, server);
        } else {
            authenticateWithOtp(sshClient, server);
        }
    }

    /** The pre-OTP path, untouched: password or key, exactly as before the feature. */
    private void authenticateLegacy(SSHClient sshClient, ServerEntity server) throws IOException {
        try {
            if (server.getPassword() != null) {
                String password = encryptionService.decrypt(server.getPassword());
                log.info("Authenticating with password for user '{}'", server.getUsername());
                sshClient.authPassword(server.getUsername(), password);
            } else if (server.getPrivateKey() != null) {
                String privateKey = encryptionService.decrypt(server.getPrivateKey());
                String rawPassphrase = server.getPrivateKeySecret();
                log.info("Authenticating with key for user '{}'", server.getUsername());
                KeyProvider keyProvider;
                if (rawPassphrase == null || rawPassphrase.isEmpty()) {
                    keyProvider = sshClient.loadKeys(privateKey, null, null);
                } else {
                    String passphrase = encryptionService.decrypt(rawPassphrase);
                    keyProvider = sshClient.loadKeys(privateKey, null, new SshPasswordFinder(passphrase));
                }
                sshClient.authPublickey(server.getUsername(), keyProvider);
            }
        } catch (UserAuthException ex) {
            // A failed login is often the first sign of an OTP requirement: the server rejects every method
            // when a second factor is missing. Name it, so the admin knows what to configure.
            throw new IOException("SSH authentication failed: " + describe(ex)
                    + " (if the server requires a one-time OTP code, set a TOTP secret for it)", ex);
        }
    }

    /**
     * Runs the stored base method first, then keyboard-interactive, so both single-method servers and the
     * OpenSSH chains {@code password,keyboard-interactive} / {@code publickey,keyboard-interactive} work:
     * the base method succeeds alone when the server needs no OTP, and the interactive provider answers the
     * OTP prompt when it does. A provider error (unrecognized prompt) is a hard failure, not a silent retry.
     */
    private void authenticateWithOtp(SSHClient sshClient, ServerEntity server) throws IOException {
        String password = server.getPassword() != null ? encryptionService.decrypt(server.getPassword()) : null;
        String secret = encryptionService.decrypt(server.getTotpSecret());

        List<AuthMethod> methods = new ArrayList<>();
        if (password != null) {
            log.info("Authenticating with password + OTP for user '{}'", server.getUsername());
            methods.add(new AuthPassword(new SshPasswordFinder(password)));
        } else if (server.getPrivateKey() != null) {
            String privateKey = encryptionService.decrypt(server.getPrivateKey());
            String rawPassphrase = server.getPrivateKeySecret();
            log.info("Authenticating with key + OTP for user '{}'", server.getUsername());
            KeyProvider keyProvider;
            if (rawPassphrase == null || rawPassphrase.isEmpty()) {
                keyProvider = sshClient.loadKeys(privateKey, null, null);
            } else {
                String passphrase = encryptionService.decrypt(rawPassphrase);
                keyProvider = sshClient.loadKeys(privateKey, null, new SshPasswordFinder(passphrase));
            }
            methods.add(new AuthPublickey(keyProvider));
        }
        methods.add(new AuthKeyboardInteractive(new OtpChallengeProvider(password, secret)));

        try {
            sshClient.auth(server.getUsername(), methods);
        } catch (UserAuthException | RuntimeException ex) {
            throw new IOException("OTP authentication failed: " + describe(ex), ex);
        }
    }

    private static final int MAX_PAYLOAD_BYTES = 64 * 1024;

    private static void ensurePayloadFits(String effectiveCommand) {
        int size = effectiveCommand.getBytes(StandardCharsets.UTF_8).length;
        if (size > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Command payload too large: " + size + " bytes (max "
                    + MAX_PAYLOAD_BYTES + "). Shorten the command or reduce environment variable values.");
        }
    }

    private static String describe(Throwable ex) {
        String message = ex.getMessage();
        return message == null || message.isBlank() ? ex.getClass().getSimpleName() : message;
    }

    private static String withEnvironmentVariables(String command, Map<String, String> environmentVariables) {
        if (environmentVariables == null || environmentVariables.isEmpty()) {
            return command;
        }
        String assignments = environmentVariables.entrySet().stream()
                .map(entry -> {
                    String name = entry.getKey();
                    if (name == null || !name.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                        throw new IllegalArgumentException("Invalid environment variable name: " + name);
                    }
                    return name + "='" + escapeSingleQuotes(entry.getValue()) + "'";
                })
                .collect(Collectors.joining(" "));
        return "export " + assignments + "; " + command;
    }

    private static String escapeSingleQuotes(String value) {
        return value == null ? "" : value.replace("'", "'\\''");
    }

    private static final int MAX_LOGGED_COMMAND_CHARS = 200;

    private static String abbreviate(String command) {
        if (command == null || command.length() <= MAX_LOGGED_COMMAND_CHARS) {
            return command;
        }
        return command.substring(0, MAX_LOGGED_COMMAND_CHARS) + "... (" + command.length() + " chars)";
    }

    @SneakyThrows
    @NonNull
    private SshExecutionResult executeInternal(SSHClient sshClient, String command, int timeoutSeconds) {
        final boolean[] timedOut = {false};
        final ByteArrayOutputStream baos = new ByteArrayOutputStream();

        Session session = sshClient.startSession();
        Session.Command sessionCommand = session.exec(command);

        Thread readerThread = Thread.startVirtualThread(() -> {
            try {
                byte[] buffer = new byte[8192];
                int bytesRead;
                while ((bytesRead = sessionCommand.getInputStream().read(buffer)) != -1) {
                    baos.write(buffer, 0, bytesRead);
                }
                while ((bytesRead = sessionCommand.getErrorStream().read(buffer)) != -1) {
                    baos.write(buffer, 0, bytesRead);
                }
            } catch (Exception ignored) {
            }
        });

        try {
            sessionCommand.join(timeoutSeconds, TimeUnit.SECONDS);
        } catch (Exception ex) {
            timedOut[0] = true;
            session.close();
        }

        readerThread.join(100);

        return new SshExecutionResult(
                baos.toString(),
                sessionCommand.getExitStatus() != null ? sessionCommand.getExitStatus() : -1,
                timedOut[0]
        );
    }

    private record SshPasswordFinder(String passphrase) implements PasswordFinder {

        @Override
        public char[] reqPassword(Resource resource) {
            return passphrase.toCharArray();
        }

        @Override
        public boolean shouldRetry(Resource resource) {
            return false;
        }
    }
}
