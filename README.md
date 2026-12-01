# SSH MCP Server

MCP server for accessing remote SSH servers.

## Features

- Authentication with password or private key (optionally with passphrase)
- OTP autopilot: a stored TOTP secret (Base32, e.g. from FreeOTP/Google Authenticator) is used to
  auto-answer a keyboard-interactive one-time-code prompt during connection (`totp_secret`)
- Passwords, keys, and passphrases are stored encrypted in PostgreSQL
- Bearer token authorization (two roles: EDIT/EXECUTE, wildcard-based server filtering), tokens stored in PostgreSQL
- Command history table keyed by `sessionId`
- Per-command environment variables (`environmentVariables` argument of `execute`); applied only to that call and not stored in the execution history
- Command execution timeouts
- Jump hosts: a server can be reached through another registered server (`connect_via`)
- Connection reuse: the commands of one agent session reuse the connections instead of reconnecting for every command
- Transport: Stateless Streamable HTTP

## Tools

| Tool                       | Purpose                                                     | Required role |
|----------------------------|-------------------------------------------------------------|---------------|
| `list_servers`             | List servers with the jump host each is reached through    |               |
| `add_server_connection`    | Add a server connection                                     | EDIT          |
| `rename_server_connection` | Rename a connection                                         | EDIT          |
| `remove_server_connection` | Remove a connection                                         | EDIT          |
| `generate_session_id`      | Generate a `sessionId` for a subsequent `execute` call      |               |
| `execute`                  | Execute a command                                           | EXECUTE       |
| `list_access_tokens`       | List all access tokens (full UUIDs, roles, executeOnly, comment) | TOKEN_ADMIN   |
| `upsert_access_token`      | Create or update an access token (returns full token value) | TOKEN_ADMIN   |
| `delete_access_token`      | Delete an access token                                      | TOKEN_ADMIN   |

## Jump hosts

A server can carry an optional `connect_via` — the name of another registered server to reach it through. The
connection is then opened hop by hop: every hop is a separate SSH connection authenticated with *that* server's
own credentials, and each hop may name a further jump host, so `app → bastion → dmz → target` works. The
target's address is read from its own stored record, so a token cannot redirect a tunnel somewhere else.

- The value is a plain name, not a reference. Nothing checks it on write, so a server can be stored before the
  server it names exists, and renaming a jump host does **not** rewrite the servers that name it — that
  reference is the administrator's to keep.
- A name that resolves to nothing is reported when the command runs, not when it is stored.
- A single command opens at most **10** connections. That bound is the only guard against a `connect_via` cycle:
  a cycle walks the limit and fails instead of looping forever.
- Using a server as a jump host does **not** require `execute` permission on it. `executeOnly` is checked against
  the target only, because the token never runs commands on the hops — it only passes through them. The hop
  names are still visible in `list_servers`, including for a hop the token is not allowed to execute on.
- On `PATCH`, an omitted `connectVia` keeps the stored value and an empty string clears it.

## Connection reuse

Every `execute` used to open a fresh SSH connection per hop and close it when the command finished. The connections
are now kept alive between the commands of one agent session and reused.

- The cache key is the `sessionId` plus the ordered list of servers the command goes through. Keep the `sessionId`
  constant across the commands of a task — a new `sessionId` means a new connection, by design.
- A jump-host chain is one entry with one connection per hop: `app → bastion → target` holds three connections and
  reuses all three.
- Parallel commands of one session share the connections; the additional SSH sessions are multiplexed over the same
  transport.
- A connection that died between commands is detected before the next command runs and rebuilt, so the command
  succeeds. A connection that dies *during* a command fails that command with a connection error.
- An idle chain is closed after `ssh.connection-cache.idle-ttl` (5 minutes by default) and rebuilt on demand.
- The keep-alive (`keepalive@openssh.com`, every 30 seconds by default) keeps a cached connection alive through NAT
  and firewalls instead of letting it go stale unnoticed.

Editing a server closes the chains that run through it, so the next command reconnects with the new credentials — no
chain keeps serving a credential that was just revoked. A command that was already running over such a chain fails
with a connection error, and an edit that lands while a connection is being established aborts that command with
"server configuration changed while connecting, retry the command" rather than caching a connection authenticated with
the old credentials.

| Property | Default | Meaning |
|---|---|---|
| `ssh.connection-cache.idle-ttl` | `5m` | how long an unused chain stays open before the sweep closes it |
| `ssh.connection-cache.keep-alive-interval` | `30s` | how often an open connection asks the server whether it is alive (minimum 1s) |
| `ssh.connection-cache.max-chains-per-session` | `10` | chains one `sessionId` may hold at once |
| `ssh.connection-cache.max-chains-total` | `100` | chains the whole server may hold at once |
| `ssh.connection-cache.sweep-interval` | `60s` | how often the idle sweep runs |

## OTP (TOTP) autopilot

A server whose SSH login asks for a one-time code (keyboard-interactive OTP, common with Google Authenticator,
FreeOTP, or PAM `google-authenticator`) can store a TOTP secret in the `totp_secret` column. At connect time
the server generates the current 6-digit code and answers the OTP prompt automatically; a password prompt in
the same keyboard-interactive session is answered with the stored password.

- The secret is the Base32 `secret=...` part of the `otpauth://totp/...` URI exported from the authenticator
  app. It is stored encrypted exactly like passwords and keys, validated on write, and never returned by the API.
- On `add_server_connection` the optional `totpSecret` argument sets it; an absent secret on `overwrite=true`
  clears the stored one (same rule as the other secrets).
- On `PATCH` an omitted `totpSecret` keeps the stored value; an explicit empty string clears it.
- Limitation: the code is generated from the server's current clock; if the server's clock drifts far from the
  client's, the OTP window may be missed (most servers accept a ±1 step skew).


## Access tokens

Tokens are bearer UUIDs stored in the `auth_tokens` table. Each token carries:

- `can_edit` — allows managing server connections (`add_server_connection`, `rename_server_connection`, `remove_server_connection`).
- `can_execute` — allows running `execute`. Restricted by `execute_only` glob patterns over server names; empty array means unrestricted.
- `is_token_admin` — allows managing access tokens via `list_access_tokens`, `upsert_access_token`, `delete_access_token`.
- `comment` — free-form operator note (e.g. owner identification), max 255 chars. On `upsert_access_token`: `null` keeps the current value; empty string clears it.

A token cannot modify or delete itself.

### Bootstrapping the first token-admin

On startup, if no token with `is_token_admin = true` exists in the database, the server auto-generates one and prints it to the logs at `WARN` level:

```
BOOTSTRAP-ADMIN-TOKEN: <uuid> -- store this UUID now, it will not be shown again
```

Save the UUID immediately — it is the only time the token value is shown. Use it as the `Authorization: Bearer <uuid>` header to call `list_access_tokens` / `upsert_access_token` / `delete_access_token`, then create a permanent admin token through the MCP tools and delete the bootstrap one.

To disable auto-bootstrap (for example, in production where the first admin is provisioned by an external process), set `BOOTSTRAP_ADMIN_TOKEN=false` or `bootstrap.admin-token.enabled=false` in configuration.

## Running with Docker Compose

See [docker-compose.yml](docker-compose.yml). Run with `docker compose up -d`.

The image is published from `main` on every push as
`ghcr.io/rcktsci/spring-ssh-mcp:<date>`, e.g. pull the latest release with:

```sh
docker pull ghcr.io/rcktsci/spring-ssh-mcp:2026-12-02
```

## MCP protocol

The server speaks the stateless streamable HTTP transport and supports the MCP protocol revision
`2026-07-28` (via the MCP Java SDK bundled with Spring AI 2.1.0). Tool calls are accepted with
`arguments` both as a JSON object and as an array of `{name, value}` pairs, so clients that use the
newest protocol revisions work without downgrading.

## Web UI

Admin panel: `http://<hostname>:3111/`. Add/edit/remove servers and auth tokens.

Auth is the `UI_MASTER_KEY` environment variable, sent as the `X-UI-Key` header.

## Connecting to OpenCode

```json
{
    "mcp": {
        "ssh": {
            "type": "remote",
            "url": "http://<hostname>:3111/mcp",
            "headers": {
                "Authorization": "Bearer <token>"
            },
            "enabled": true
        }
    }
}
```
