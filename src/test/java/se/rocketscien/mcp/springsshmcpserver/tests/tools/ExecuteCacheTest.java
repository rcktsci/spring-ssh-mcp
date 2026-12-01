package se.rocketscien.mcp.springsshmcpserver.tests.tools;

import java.util.concurrent.TimeUnit;

import lombok.SneakyThrows;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import se.rocketscien.mcp.springsshmcpserver.service.ServerManagementService;
import se.rocketscien.mcp.springsshmcpserver.ssh.SshService;
import se.rocketscien.mcp.springsshmcpserver.tests.BaseCallToolTest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The cache must not outlive the server row it was built from: an administrator's edit closes the chains
 * routed through that server, and the idle sweep closes chains nobody uses. Both are observed through the
 * build counter, so the assertion is about real connection builds, not bookkeeping.
 */
class ExecuteCacheTest extends BaseCallToolTest {

    @Autowired
    private SshService sshService;
    @Autowired
    private ServerManagementService serverManagementService;

    @Test
    void update_evicts_chain() {
        addServerConnection("test-ssh");
        long before = sshService.chainBuildCount();
        var first = getExecResult(execute("test-ssh", "echo one", "evict-session", 10));
        assertThat(first.get("stdout").asText().trim()).isEqualTo("one");
        assertThat(sshService.chainBuildCount() - before).isEqualTo(1);

        var server = serverRepository.findByName("test-ssh").orElseThrow();
        // An edit that changes nothing but triggers the eviction hook: host and port are written back as is.
        serverManagementService.updateServer(server.getId(), null, server.getHost(), server.getPort(),
                                             null, null, null, null, null, null);

        var second = getExecResult(execute("test-ssh", "echo two", "evict-session", 10));
        assertThat(second.get("stdout").asText().trim()).isEqualTo("two");
        assertThat(sshService.chainBuildCount() - before).isEqualTo(2);
    }
}
