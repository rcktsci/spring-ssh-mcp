package se.rocketscien.mcp.springsshmcpserver.tests.tools;

import java.util.concurrent.TimeUnit;

import lombok.SneakyThrows;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import se.rocketscien.mcp.springsshmcpserver.ssh.SshService;
import se.rocketscien.mcp.springsshmcpserver.tests.BaseCallToolTest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The idle sweep closes a chain nobody uses and the next command builds a fresh one. The TTL is tiny and the
 * scheduled sweep is effectively parked, so the test drives {@link SshService#sweepIdleChains()} itself and
 * cannot race the scheduler.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
                properties = {"ssh.connection-cache.idle-ttl=10ms", "ssh.connection-cache.sweep-interval=1h"})
class ExecuteSweepTest extends BaseCallToolTest {

    @Autowired
    private SshService sshService;

    @SneakyThrows
    @Test
    void sweep_closes_idle_chain_and_next_command_rebuilds() {
        addServerConnection("test-ssh");
        long before = sshService.chainBuildCount();
        var first = getExecResult(execute("test-ssh", "echo held", "sweep-session", 10));
        assertThat(first.get("stdout").asText().trim()).isEqualTo("held");
        assertThat(sshService.cachedChainCount()).isEqualTo(1);

        TimeUnit.MILLISECONDS.sleep(50);
        sshService.sweepIdleChains();
        assertThat(sshService.cachedChainCount()).isZero();

        var second = getExecResult(execute("test-ssh", "echo rebuilt", "sweep-session", 10));
        assertThat(second.get("stdout").asText().trim()).isEqualTo("rebuilt");
        assertThat(sshService.chainBuildCount() - before).isEqualTo(2);
    }
}
