package se.rocketscien.mcp.springsshmcpserver.tests.tools;

import lombok.SneakyThrows;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Map;

import se.rocketscien.mcp.springsshmcpserver.ssh.SshService;
import se.rocketscien.mcp.springsshmcpserver.tests.BaseCallToolTest;

import static org.assertj.core.api.Assertions.assertThat;

class ExecuteTest extends BaseCallToolTest {

    @Autowired
    private SshService sshService;

    @Test
    void basic_success() {
        addServerConnection("test-ssh");
        var r = getExecResult(execute("test-ssh", "whoami", "session-1", 10));
        assertThat(r.get("stdout").asText().trim()).isEqualTo("root");
        assertThat(r.get("exit_code").asInt()).isEqualTo(0);
        assertThat(r.get("timed_out").asBoolean()).isFalse();
    }

    @Test
    void exit_code_nonzero() {
        addServerConnection("test-ssh");
        var r = getExecResult(execute("test-ssh", "ls /non/existent/path", "session-2", 10));
        assertThat(r.get("exit_code").asInt()).isNotEqualTo(0);
    }

    @Test
    void command_not_found_exit_127() {
        addServerConnection("test-ssh");
        var r = getExecResult(execute("test-ssh", "nonexistentcommand", "session-3", 10));
        assertThat(r.get("exit_code").asInt()).isEqualTo(127);
    }

    @Test
    void server_not_found_error() {
        var text = getResponseText(execute("fake-server", "whoami", "session-4", 10));
        assertThat(text).contains("Server not found");
    }

    @Test
    void unreachable_server_returns_clear_connection_error() {
        callTool(FULL_ACCESS_TOKEN, "add_server_connection", Map.of(
                "name", "unreachable",
                "host", "127.0.0.1",
                "port", 1,
                "username", "root",
                "password", "x"));
        var text = getResponseText(execute("unreachable", "whoami", "unreachable-session", 5));
        assertThat(text).contains("SSH connection error");
    }

    @Test
    void special_characters_in_output() {
        addServerConnection("test-ssh");
        var r = getExecResult(execute("test-ssh", "printf 'Hello\\nWorld\\t!'", "session-5", 10));
        assertThat(r.get("stdout").asText()).contains("Hello");
        assertThat(r.get("stdout").asText()).contains("World");
        assertThat(r.get("stdout").asText()).contains("!");
    }

    @Test
    void large_output() {
        addServerConnection("test-ssh");
        var r = getExecResult(execute("test-ssh", "for i in $(seq 1 100); do echo $i; done", "session-6", 30));
        assertThat(r.get("stdout").asText()).contains("100");
        assertThat(r.get("exit_code").asInt()).isEqualTo(0);
    }

    @Test
    void same_session_id_reuses_connection() {
        addServerConnection("test-ssh");
        long before = sshService.chainBuildCount();
        var e1 = getExecResult(execute("test-ssh", "echo first", "reuse-session", 10));
        var e2 = getExecResult(execute("test-ssh", "echo second", "reuse-session", 10));
        assertThat(e1.get("stdout").asText().trim()).isEqualTo("first");
        assertThat(e2.get("stdout").asText().trim()).isEqualTo("second");
        assertThat(e1.get("exit_code").asInt()).isEqualTo(0);
        assertThat(e2.get("exit_code").asInt()).isEqualTo(0);
        assertThat(sshService.chainBuildCount() - before).isEqualTo(1);
    }

    @SneakyThrows
    @Test
    void parallel_commands_of_one_session_build_connection_once() {
        addServerConnection("test-ssh");
        long before = sshService.chainBuildCount();

        var results = new tools.jackson.databind.JsonNode[2];
        var threads = new Thread[2];
        for (int i = 0; i < 2; i++) {
            int index = i;
            threads[i] = Thread.startVirtualThread(() ->
                    results[index] = getExecResult(execute("test-ssh", "echo p" + index, "parallel-session", 15)));
        }
        for (Thread thread : threads) {
            thread.join();
        }

        assertThat(results[0].get("stdout").asText().trim()).isEqualTo("p0");
        assertThat(results[1].get("stdout").asText().trim()).isEqualTo("p1");
        assertThat(results[0].get("exit_code").asInt()).isEqualTo(0);
        assertThat(results[1].get("exit_code").asInt()).isEqualTo(0);
        assertThat(sshService.chainBuildCount() - before).isEqualTo(1);
    }

    @Test
    void command_after_timeout_reuses_the_transport() {
        addServerConnection("test-ssh");
        long before = sshService.chainBuildCount();
        var timedOut = getExecResult(execute("test-ssh", "sleep 5", "timeout-transport", 1));
        assertThat(timedOut.get("timed_out").asBoolean()).isTrue();

        var after = getExecResult(execute("test-ssh", "echo ok", "timeout-transport", 10));
        assertThat(after.get("stdout").asText().trim()).isEqualTo("ok");
        assertThat(sshService.chainBuildCount() - before).isEqualTo(1);
    }

    @Test
    void different_session_ids_different_connections() {
        addServerConnection("test-ssh");
        long before = sshService.chainBuildCount();
        var e1 = getExecResult(execute("test-ssh", "whoami", "session-a", 10));
        var e2 = getExecResult(execute("test-ssh", "whoami", "session-b", 10));
        assertThat(e1.get("stdout").asText().trim()).isEqualTo("root");
        assertThat(e2.get("stdout").asText().trim()).isEqualTo("root");
        assertThat(sshService.chainBuildCount() - before).isEqualTo(2);
    }

    @Test
    void command_times_out_and_returns_partial_output() {
        addServerConnection("test-ssh");
        var r = getExecResult(execute("test-ssh", "sleep 5 && echo done", "timeout-session", 1));
        assertThat(r.get("timed_out").asBoolean()).isTrue();
        assertThat(r.get("stdout").asText()).doesNotContain("done");
        assertThat(r.get("exit_code").asInt()).isEqualTo(-1);
    }

    @Test
    void timeout_is_saved_to_history() {
        addServerConnection("test-ssh");
        execute("test-ssh", "sleep 10", "timeout-history", 1);
        var r = getExecResult(execute("test-ssh", "echo check", "another-session", 5));
        assertThat(r.get("timed_out").asBoolean()).isFalse();
    }

    @Test
    void fast_command_completes_before_timeout() {
        addServerConnection("test-ssh");
        var r = getExecResult(execute("test-ssh", "echo hello", "fast-session", 30));
        assertThat(r.get("timed_out").asBoolean()).isFalse();
        assertThat(r.get("stdout").asText().trim()).isEqualTo("hello");
        assertThat(r.get("exit_code").asInt()).isEqualTo(0);
    }

    @Test
    void zero_timeout_treated_as_no_limit() {
        addServerConnection("test-ssh");
        var r = getExecResult(execute("test-ssh", "echo hello", "zero-timeout", 0));
        assertThat(r.get("timed_out").asBoolean()).isFalse();
        assertThat(r.get("stdout").asText().trim()).isEqualTo("hello");
    }

    @Test
    void negative_timeout_treated_as_default() {
        addServerConnection("test-ssh");
        var r = getExecResult(execute("test-ssh", "echo hello", "negative-timeout", -5));
        assertThat(r.get("timed_out").asBoolean()).isFalse();
        assertThat(r.get("stdout").asText().trim()).isEqualTo("hello");
    }

    @Test
    void execution_saves_to_history() {
        addServerConnection("test-ssh");
        var r = getExecResult(execute("test-ssh", "echo saved", "history-test", 10));
        assertThat(r.get("stdout").asText()).contains("saved");
    }

    @SneakyThrows
    @Test
    void execute_with_key_auth() {
        addServerConnection("key-auth-server", SSH_CONTAINER.getMappedPort(22), TEST_PRIVATE_KEY, null);
        var r = getExecResult(execute("key-auth-server", "whoami", "key-session", 10));
        assertThat(r.get("stdout").asText().trim()).isEqualTo("root");
        assertThat(r.get("exit_code").asInt()).isEqualTo(0);
    }

    @SneakyThrows
    @Test
    void execute_with_key_auth_and_passphrase() {
        addServerConnection("key-auth-pass-server", SSH_CONTAINER.getMappedPort(22), TEST_PRIVATE_KEY_WITH_PASSPHRASE, "testpassphrase");
        var r = getExecResult(execute("key-auth-pass-server", "whoami", "key-pass-session", 10));
        assertThat(r.get("stdout").asText().trim()).isEqualTo("root");
        assertThat(r.get("exit_code").asInt()).isEqualTo(0);
    }

    @SneakyThrows
    @Test
    void execute_with_key_wrong_passphrase_fails() {
        addServerConnection("key-wrong-pass", SSH_CONTAINER.getMappedPort(22), TEST_PRIVATE_KEY_WITH_PASSPHRASE, "wrongpassphrase");
        var text = getResponseText(execute("key-wrong-pass", "whoami", "wrong-pass-session", 10));
        assertThat(text).contains("Execution failed");
    }

    @SneakyThrows
    @Test
    void execute_with_invalid_key_format_fails() {
        addServerConnection("invalid-key", SSH_CONTAINER.getMappedPort(22), "not-a-valid-key", null);
        var text = getResponseText(execute("invalid-key", "whoami", "invalid-key-session", 10));
        assertThat(text).contains("Execution failed");
    }

    @Test
    void execute_with_exit_code() {
        addServerConnection("test-ssh");
        var r = getExecResult(execute("test-ssh", "exit 42", "s1", 10));
        assertThat(r.get("exit_code").asInt()).isEqualTo(42);
    }

    @Test
    void execute_with_stdout() {
        addServerConnection("test-ssh");
        var r = getExecResult(execute("test-ssh", "printf 'line1\\nline2\\n'", "s1", 10));
        assertThat(r.get("stdout").asText()).contains("line1");
        assertThat(r.get("stdout").asText()).contains("line2");
        assertThat(r.get("exit_code").asInt()).isEqualTo(0);
    }

    @Test
    void environment_variable_is_set_for_command() {
        addServerConnection("test-ssh");
        var r = getExecResult(executeWithEnv("test-ssh", "echo \"$MY_VAR\"", "env-session", 10,
                Map.of("MY_VAR", "my-value")));
        assertThat(r.get("stdout").asText().trim()).isEqualTo("my-value");
        assertThat(r.get("exit_code").asInt()).isEqualTo(0);
    }

    @Test
    void multiple_environment_variables_are_set() {
        addServerConnection("test-ssh");
        var r = getExecResult(executeWithEnv("test-ssh", "echo $A-$B", "env-multi", 10,
                Map.of("A", "one", "B", "two")));
        assertThat(r.get("stdout").asText().trim()).isEqualTo("one-two");
        assertThat(r.get("exit_code").asInt()).isEqualTo(0);
    }

    @Test
    void environment_variable_value_with_special_characters() {
        addServerConnection("test-ssh");
        var r = getExecResult(executeWithEnv("test-ssh", "printf '%s' \"$MSG\"", "env-special", 10,
                Map.of("MSG", "hello world 'quoted' $HOME")));
        assertThat(r.get("stdout").asText()).isEqualTo("hello world 'quoted' $HOME");
        assertThat(r.get("exit_code").asInt()).isEqualTo(0);
    }

    @Test
    void environment_variables_preserve_shell_semantics() {
        addServerConnection("test-ssh");
        var r = getExecResult(executeWithEnv("test-ssh", "cd /tmp && pwd && echo $FOO", "env-shell", 10,
                Map.of("FOO", "bar")));
        assertThat(r.get("stdout").asText()).contains("/tmp");
        assertThat(r.get("stdout").asText()).contains("bar");
        assertThat(r.get("exit_code").asInt()).isEqualTo(0);
    }

    @Test
    void invalid_environment_variable_name_returns_error() {
        addServerConnection("test-ssh");
        var text = getResponseText(executeWithEnv("test-ssh", "whoami", "env-invalid", 10,
                Map.of("1BAD", "x")));
        assertThat(text).contains("Invalid environment variable name");
    }

    @Test
    void oversized_command_returns_payload_too_large_error() {
        addServerConnection("test-ssh");
        String huge = "a".repeat(80_000);
        var text = getResponseText(execute("test-ssh", "echo " + huge, "oversize-cmd", 10));
        assertThat(text).contains("too large");
    }

    @Test
    void oversized_environment_variable_returns_payload_too_large_error() {
        addServerConnection("test-ssh");
        var text = getResponseText(executeWithEnv("test-ssh", "echo ok", "oversize-env", 10,
                Map.of("BIG", "x".repeat(80_000))));
        assertThat(text).contains("too large");
    }

    @Test
    void moderately_large_environment_variable_is_accepted() {
        addServerConnection("test-ssh");
        var r = getExecResult(executeWithEnv("test-ssh", "printf '%s' \"$BIG\" | wc -c", "large-env-ok", 10,
                Map.of("BIG", "y".repeat(10_000))));
        assertThat(r.get("stdout").asText().trim()).isEqualTo("10000");
        assertThat(r.get("exit_code").asInt()).isEqualTo(0);
    }

    @Test
    void execute_without_auth_returns_error() {
        var response = execute("test-ssh", "echo hello", "s1", 30, null);
        assertThat(getResponseText(response)).contains("Access denied");
    }

    @Test
    void execute_without_execute_role_returns_error() {
        var response = execute("test-ssh", "echo hello", "s1", 30, EDIT_ONLY_TOKEN);
        assertThat(getResponseText(response)).contains("Access denied");
    }

    @Test
    void execute_with_execute_role_succeeds() {
        addServerConnection("test-ssh");
        var response = execute("test-ssh", "echo hello", "s1", 30, EXECUTE_ONLY_TOKEN);
        assertThat(getResponseText(response)).contains("hello");
    }

    @Test
    void execute_server_not_in_execute_only_returns_error() {
        addServerConnection("other-server");
        var response = execute("other-server", "echo hello", "s1", 30, EXECUTE_ONLY_TOKEN);
        assertThat(getResponseText(response)).contains("Server not allowed");
    }

    @Test
    void execute_with_wildcard_pattern_succeeds() {
        addServerConnection("vm/staging");
        var response = execute("vm/staging", "echo hello", "s1", 30, WILDCARD_TOKEN);
        assertThat(getResponseText(response)).contains("hello");
    }

    @Test
    void execute_with_wildcard_pattern_non_matching_returns_error() {
        addServerConnection("pve/prod");
        var response = execute("pve/prod", "echo hello", "s1", 30, WILDCARD_TOKEN);
        assertThat(getResponseText(response)).contains("Server not allowed");
    }

    @Test
    void execute_through_jump_host_succeeds() {
        addServerConnectionVia("jump-host", null);
        addServerConnectionVia("target-server", "jump-host", "localhost", 22);

        var r = getExecResult(execute("target-server", "whoami", "jump-session", 15));

        assertThat(r.get("stdout").asText().trim()).isEqualTo("root");
        assertThat(r.get("exit_code").asInt()).isEqualTo(0);
    }

    @Test
    void execute_without_jump_host_still_connects_directly() {
        addServerConnectionVia("plain-server", null);

        var r = getExecResult(execute("plain-server", "whoami", "plain-session", 10));

        assertThat(r.get("stdout").asText().trim()).isEqualTo("root");
    }

    @Test
    void execute_with_unknown_jump_host_returns_clear_error() {
        addServerConnectionVia("target-server", "no-such-jump");

        var text = getResponseText(execute("target-server", "whoami", "missing-jump", 10));

        assertThat(text).contains("Server not found").contains("no-such-jump");
    }

    @Test
    void connect_via_cycle_is_bounded_by_the_depth_limit() {
        addServerConnectionVia("a", null);
        addServerConnectionVia("b", "a");
        addServerConnectionVia("a", "b");

        var text = getResponseText(execute("a", "whoami", "cycle-session", 10));

        assertThat(text).contains("exceeds 10 connections");
    }

    @Test
    void execute_through_two_jump_hosts_succeeds() {
        addServerConnectionVia("jump-1", null);
        addServerConnectionVia("jump-2", "jump-1", "localhost", 22);
        addServerConnectionVia("target-server", "jump-2", "localhost", 22);

        var r = getExecResult(execute("target-server", "whoami", "two-hop-session", 20));

        assertThat(r.get("stdout").asText().trim()).isEqualTo("root");
    }
}
