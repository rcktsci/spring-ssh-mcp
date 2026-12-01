package se.rocketscien.mcp.springsshmcpserver.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// Tunables for the cached SSH connections of `SshService`.
///
/// @param idleTtl            how long an unused chain stays open before the sweep closes it
/// @param keepAliveInterval  how often an open connection asks the server it is alive
/// @param maxChainsPerSession chains one sessionId may hold at once, one per target server usually
/// @param maxChainsTotal     chains the whole service may hold at once across all sessions
/// @param sweepInterval      how often the idle sweep runs
@ConfigurationProperties(prefix = "ssh.connection-cache")
public record SshConnectionCacheProperties(Duration idleTtl,
                                           Duration keepAliveInterval,
                                           int maxChainsPerSession,
                                           int maxChainsTotal,
                                           Duration sweepInterval) {

    public SshConnectionCacheProperties {
        idleTtl = idleTtl != null ? idleTtl : Duration.ofMinutes(5);
        keepAliveInterval = keepAliveInterval != null ? keepAliveInterval : Duration.ofSeconds(30);
        maxChainsPerSession = maxChainsPerSession > 0 ? maxChainsPerSession : 10;
        maxChainsTotal = maxChainsTotal > 0 ? maxChainsTotal : 100;
        sweepInterval = sweepInterval != null ? sweepInterval : Duration.ofSeconds(60);
        // SSHJ counts the keep-alive interval in whole seconds and starts the keep-alive thread only when
        // it is positive, so a shorter interval would silently disable it instead of keeping the NAT alive.
        if (keepAliveInterval.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException("keepAliveInterval must be at least 1 second, got " + keepAliveInterval);
        }
    }
}
