# Connecting an AI Client

How to register the server with an MCP client, set its environment variables and run it by hand.
The [README Quickstart](../README.md#quickstart) has the short version.

- [Protocol compatibility](#protocol-compatibility)
- [Streamable HTTP](#streamable-http)
- [Claude Code](#claude-code)
- [Codex CLI](#codex-cli)
- [OpenCode](#opencode)
- [VS Code with GitHub Copilot](#vs-code-with-github-copilot)
- [Other clients](#other-clients)
- [Environment variables](#environment-variables)
- [Processing settings](#processing-settings)
- [Tips for every client](#tips-for-every-client)
- [JBang](#jbang)
- [Docker](#docker)
- [Running by hand](#running-by-hand)

By default the client starts a local stdio process. The command is
`java`, the arguments are `-jar <absolute-path>/mail-mcp-server.jar`. No port is opened. The
mailboxes come from [`connections.json`](connections.md); credentials are kept out of the client
configuration.

| Client | Where the server is registered |
|---|---|
| [Claude Code](#claude-code) | `claude mcp add` → `~/.claude.json` (user) or `.mcp.json` (project) |
| [Codex CLI](#codex-cli) | `~/.codex/config.toml` |
| [OpenCode](#opencode) | `~/.config/opencode/opencode.json` (global) or `opencode.json` (project) |
| [VS Code with GitHub Copilot](#vs-code-with-github-copilot) | `.vscode/mcp.json` (workspace) or the user `mcp.json` |
| [Cursor, Claude Desktop, others](#other-clients) | the client's `mcpServers` JSON |

Once registered, ask the agent which mailboxes it can read; it calls `listConnections` and lists
the entries of your `connections.json`.

## Protocol compatibility

The server defaults to MCP `2026-07-28` on both transports. Clients can discover tools with
`server/discover` followed by `tools/list`. After registration, try `listConnections`
and `syncStatus` for one configured connection. Both work offline.

If the client reports an unsupported protocol version or a rejected `initialize` request,
update the client and restart it. For a client that still needs the old handshake, set
`SPRING_AI_MCP_SERVER_PROTOCOL=STREAMABLE` in the server process environment and restart
that process. This changes the handshake without changing the transport. All clients of
one HTTP process must use the same protocol mode.

## Streamable HTTP

Start the jar once in a separate PowerShell window to share it across projects. Set the
mailbox configuration and any credential variables in that process's environment. Keep
the window open. The server ignores stdin and continues a background sync when clients
disconnect. Stop it with `Ctrl+C`.

```powershell
$env:MAIL_MCP_TRANSPORT = "http"
java -jar C:/tools/mail-mcp-server.jar
```

By default any local process can access every configured mailbox through the endpoint.
Set `MAIL_MCP_HTTP_TOKEN` to a private, high-entropy value in the server and client
environments to require a bearer token. See [HTTP access](security.md#http-access).
The examples below assume a token. Replace the client's stdio entry for this server.

For Codex, merge the feature into any existing `[features]` table in `~/.codex/config.toml`.
If HTTP startup reports a missing `Mcp-Method` header, enable this flag in clients that
support it or use the [older handshake](#protocol-compatibility).

```toml
[features]
mcp_2026_07_28 = true

[mcp_servers.mail]
url = "http://127.0.0.1:8091/mcp"
bearer_token_env_var = "MAIL_MCP_HTTP_TOKEN"
```

For OpenCode or its service behind OpenChamber, merge this into `opencode.json`:

```json
{
  "mcp": {
    "mail": {
      "type": "remote",
      "url": "http://127.0.0.1:8091/mcp",
      "oauth": false,
      "headers": { "Authorization": "Bearer {env:MAIL_MCP_HTTP_TOKEN}" }
    }
  }
}
```

For a token-free server omit `bearer_token_env_var` or `headers`. Restart the
client and try `listConnections`. A 401 means the token is missing or incorrect. For a
403 check the host and browser origin. To return to stdio, unset `MAIL_MCP_TRANSPORT`
in the environment used to launch the jar and restore the client's command entry.

## Claude Code

```powershell
claude mcp add --scope user mail -- java -jar C:/tools/mail-mcp-server.jar
```

`--scope user` makes the server available in every project (stored in `~/.claude.json`); without
it the server is added to the current project only. The `--` separates Claude Code's own options
from the server command. `claude mcp list` shows whether the server started; inside a session,
`/mcp` shows its status and reconnects it.

## Codex CLI

```powershell
codex mcp add mail -- java -jar C:/tools/mail-mcp-server.jar
```

or directly in `~/.codex/config.toml`:

```toml
[mcp_servers.mail]
command = "java"
args = ["-jar", 'C:\tools\mail-mcp-server.jar']
```

A TOML literal string (single quotes) needs no escaping of backslashes. Codex gives a server 10 s
to start (`startup_timeout_sec`); raise it on a slow machine, since a server that misses the
deadline is left out.

## OpenCode

In `~/.config/opencode/opencode.json` (or `opencode.jsonc`), or a project's `opencode.json`:

```json
{
  "$schema": "https://opencode.ai/config.json",
  "mcp": {
    "mail": {
      "type": "local",
      "command": ["java", "-jar", "C:/tools/mail-mcp-server.jar"],
      "enabled": true
    }
  }
}
```

`command` is one array holding the program and its arguments. Add `"timeout": 15000`
(milliseconds) if the server shows up without tools on a slow start.

Keep [OpenCode's protocol selection](https://opencode.ai/docs/mcp-servers/#protocol-version)
on `auto`. When using OpenChamber, update and restart the
[OpenCode service](https://github.com/openchamber/openchamber/blob/main/packages/docs/content/docs/opencode-server.mdx)
that OpenChamber connects to. A running service can still be using an older OpenCode binary.

## VS Code with GitHub Copilot

In `.vscode/mcp.json` for one workspace, or in the user-level `mcp.json` opened with the
**MCP: Open User Configuration** command:

```json
{
  "servers": {
    "mail": {
      "type": "stdio",
      "command": "java",
      "args": ["-jar", "C:/tools/mail-mcp-server.jar"]
    }
  }
}
```

The top-level key is `servers`, not `mcpServers`. **MCP: List Servers** starts, stops and
restarts the server and shows its output.

## Other clients

Cursor (`.cursor/mcp.json` or `~/.cursor/mcp.json`), Claude Desktop
(`claude_desktop_config.json`) and most other clients use the common `mcpServers` shape:

```json
{
  "mcpServers": {
    "mail": {
      "command": "java",
      "args": ["-jar", "C:/tools/mail-mcp-server.jar"]
    }
  }
}
```

## Environment variables

The server has no mandatory environment variables. A password placeholder such as
`${MAIL_WORK_PASSWORD}` in `connections.json` requires that variable in the server's environment
before startup. A variable set in a terminal is inherited only by clients started from that
terminal; an already running client or one opened from the desktop will not receive it.
See [password environment variables](connections.md#environment-variables), or choose Credential
Manager or a password command to avoid supplying a password through the client environment.

These settings change the server's defaults:

| Variable | Default | Meaning |
|---|---|---|
| `MAIL_MCP_TRANSPORT` | `stdio` | `stdio` or `http`, one transport per process |
| `MAIL_MCP_HTTP_ADDRESS` | `127.0.0.1` | HTTP bind address |
| `MAIL_MCP_HTTP_PORT` | `8091` | HTTP port for `/mcp` |
| `MAIL_MCP_HTTP_TOKEN` | unset | Optional. When set, every request needs a bearer token. Without it, binding outside loopback logs a warning |
| `MAIL_MCP_HTTP_ALLOWED_HOSTS` | unset | Additional comma-separated host names or IP literals without ports |
| `MAIL_MCP_HTTP_ALLOWED_ORIGINS` | unset | Additional comma-separated HTTP(S) origins including scheme and any port |
| `MAIL_MCP_DATA_DIR` | `%USERPROFILE%\.mail-mcp-server` | Root of local data, logs and models |
| `MAIL_MCP_CONNECTIONS_FILE` | `<data-dir>\connections.json` | The [connections file](connections.md) |
| `MAIL_MCP_REDACT_SECRETS` | `false` | Replace recognized secrets in tool responses ([Secret filter](security.md#secret-filter)) |
| `MAIL_MCP_EMBEDDING_MODEL` | `user2-small` | Local model id, or `none` for lexical-only search. Omission selects the built-in `user2-small` (`vectorVersion=user2-small-v1`, `maxTokens=4096`). Any other valid single-segment id loads a manually installed model in `<data-dir>\models\<id>\` |
| `MAIL_MCP_ONNX_DEVICE` | `auto` | `auto` tries CUDA device 0 then falls back to CPU; `cpu`; `cuda`; or `cuda:<id>`. Changing only the device needs no rebuild |

Model settings apply to the MCP server and the user-run commands. The server does not load, check
or download model files at startup or on reading tools. With vectors enabled, the first `sync`,
`mail-sync`, `mail-reindex` or `mail-reprocess` prepares the selected model; for the built-in
`user2-small` this automatically fetches only missing or corrupt files from the pinned HTTPS
Hugging Face source (`Pood666/USER2-small` @ `d89a03d851150c462f6db888b81d3b8d9aa0e7f3`) into
`<data-dir>\models\user2-small\` (about 143 MB), verifies pinned sizes and SHA-256 digests, and
reuses the loaded model for the rest of the process. A manual model (`MAIL_MCP_EMBEDDING_MODEL=<id>`)
requires `model.json`, `model.onnx` (plus any external weight files) and `tokenizer.json` in
`<data-dir>\models\<id>\` and never downloads; `model.json` holds `vectorVersion` and `maxTokens`,
optional `queryPrefix`, `passagePrefix`, `pooling` (`mean`/`cls`), `cpuBatchSize` (default 1) and
`cudaBatchSize` (default 4). Invalid ids, missing files or malformed `model.json` fail clearly.

Changing the selected model, enabling or disabling vectors, or changing a model's `vectorVersion`
requires an explicit `mail-reindex <connection>` per connection; sync and `mail-reprocess` refuse
a mismatched index before changing it or signing in. Restart the server after changing either
setting. `MAIL_MCP_EMBEDDING_MODEL=none` uses lexical search and reads without model files, network
requests or native model initialization. The bundled ONNX Runtime supports CPU on Windows and Linux
x64 and optional NVIDIA CUDA; it bundles no macOS or ARM64 native libraries. In Docker, the model
cache lives under the mounted `/data` directory; the first indexing with vectors needs outbound
HTTPS access to the pinned model files. [Search modes](search.md#search-modes) describe search
behavior and fallbacks.

Set them where the client starts the server, then restart it. Claude Code:

```powershell
claude mcp add --scope user --env MAIL_MCP_REDACT_SECRETS=true mail -- java -jar C:/tools/mail-mcp-server.jar
```

In JSON configurations add an `env` object next to `command` (`environment` in OpenCode):

```json
"env": { "MAIL_MCP_REDACT_SECRETS": "true" }
```

In Codex, add `env = { MAIL_MCP_REDACT_SECRETS = "true" }` to the server's table. The
[commands](commands.md) you run in a terminal read the same variables from your shell, so set
them there too if you change the data directory or the connections file.

## Processing settings

The server and all commands load [the packaged defaults](../src/main/resources/application.yml).
To override individual values, put an `application.yml` in the working directory. If your MCP
client and terminal start in different directories, set `SPRING_CONFIG_ADDITIONAL_LOCATION`
to the same absolute file URI in both environments, for example `file:///C:/mail/application.yml`.
Restart the server after editing the file. A partial override can be as small as this:

```yaml
mail-mcp:
  search:
    vector-candidates: 800
    semantic-snippet-chars: 450
  conversion:
    pandoc-executable: 'C:/Program Files/Pandoc/pandoc.exe'
```

All keys below are relative to `mail-mcp`. Sizes use binary units (`1MB` = 1,048,576 bytes).
Use positive limits and durations. Search settings affect hybrid search without rebuilding the index.

| Key | Default | Effect |
|---|---:|---|
| `search.vector-candidates` | 500 | Nearest chunks requested before grouping |
| `search.branch-groups` | 100 | Groups retained separately for lexical and vector ranking |
| `search.fused-groups` | 100 | Groups retained after fusion, before paging |
| `search.rrf-k` | 20 | Constant added to each one-based rank. Zero is also valid |
| `search.semantic-snippet-chars` | 300 | Maximum semantic context before the ellipsis |
| `chunking.max-chars` | 4096 | Maximum UTF-16 code units per chunk, minimum 2 |
| `indexing.commit-interval` | 100 | Messages between intermediate index commits |
| `sync.max-message-size` | 64MB | Maximum MIME download per EWS or IMAP message |
| `sync.imap-fetch-size` | 256KB | IMAP partial fetch block, at most 2,147,483,647 bytes |
| `conversion.pandoc-executable` | pandoc | Executable name on PATH or a path without arguments |
| `conversion.max-attachment-size` | 20MB | Maximum file size for text extraction |
| `conversion.max-xlsx-size` | 5MB | Additional limit for XLSX, which must satisfy both limits |
| `model-download.connect-timeout` | 30s | HTTP connection timeout for built-in models |
| `model-download.request-timeout` | 30m | HTTP request timeout for each built-in model file |

Changing `chunking.max-chars` requires `mail-reindex <connection>` for each existing index.
Until then you can still read it. To apply new conversion limits to already indexed attachments,
run `mail-reindex <connection>` as well. Raising the download limit does not retry messages
previously marked as too large. Reindexing only uses originals already on disk.

The [built-in model descriptor](../src/main/resources/models/user2-small/model.json) uses the
same inference fields as a manual `model.json`. For a manual model, set a unique `vectorVersion`
and a positive integer `maxTokens`. Only the packaged descriptor supplies trusted download
metadata. A manual descriptor cannot enable downloads.

The default Lucene codec accepts vectors of up to 1,024 dimensions. This limit is independent of
`maxTokens`. If a model exceeds it, `mail-reindex` stops before replacing the existing index.

## Tips for every client

- **Use absolute paths.** The client picks the working directory, so a relative jar path breaks.
  In JSON, write Windows paths with forward slashes (`C:/tools/mail-mcp-server.jar`) or doubled
  backslashes.
- **Java 25.** If `java` on the `PATH` is older, put the full path of a JDK 25 `java` binary in
  `command`.
- **Optional Lucene SIMD acceleration.** Pass `--add-modules`, `jdk.incubator.vector` before `-jar`
  to enable Java's Vector API for faster Lucene HNSW vector search and remove the Lucene startup
  warning (this does not change ONNX Runtime embedding speed, which already uses native SIMD).
- **Pandoc** must be on the client's `PATH` or set via `conversion.pandoc-executable`.
  After installing pandoc, restart the client so that it sees the new `PATH`.
- **Restart after editing `connections.json`**: the server reads it once at startup.
- **Windows Credential Manager:** add the generic credentials under the same Windows user that
  runs the client. After changing a stored password, restart the server to clear its cached value.
  [Setup and password changes](connections.md#windows-credential-manager).
- **Independent tool calls** can run concurrently in one process. Match replies by JSON-RPC
  request ID. For dependent calls, wait for the first reply before sending the next request.
- **Several clients at once** may run their own server processes over the same data directory.
  All of them read; only one process writes a connection at a time. `sync` returns
  `lockedByOtherProcess` when another process holds the write lock, including an offline command
  such as `mail-reindex`. That call starts no sync; `syncStatus` reports sync runs only and may
  still describe an older run while an offline command holds the lock.
- **Synchronization runs in the background.** `sync` returns at once; the agent follows it with
  `syncStatus`, so no long tool timeout is needed. `started` means launched, and `alreadyRunning`
  means an existing run is in progress; use `syncStatus` rather than repeating `sync` to monitor
  either. A `completed` state can still have a nonzero `failed` count for individual messages.
  The run stops if the server exits. The next `sync` continues without downloading stored
  messages again. For the first synchronization of a large mailbox, you can use
  [`mail-sync`](commands.md#mail-sync) in a terminal instead.
- **Replacing the jar** fails on Windows while a client keeps the server running. Stop the server
  in the client first, then reconnect.

## JBang

[JBang](https://www.jbang.dev/) downloads the released jar, and a JDK when Java 25 is not
installed, then starts the server as an ordinary local process:

```powershell
jbang --quiet mail-mcp-server@igorolv/mail-mcp-server
```

Without JBang installed, Node.js can fetch it:

```powershell
npx -y @jbangdev/jbang --quiet mail-mcp-server@igorolv/mail-mcp-server
```

Either command is what an MCP client should launch: the command is `jbang` and the arguments are
`--quiet` and `mail-mcp-server@igorolv/mail-mcp-server`.

- **Same data and passwords as the jar.** The server reads the same `connections.json` and data
  directory, and every password source works, including Windows Credential Manager.
- **Pandoc is still required**. JBang does not install it.
- **Keep `--quiet`:** it stops JBang from printing its own messages while the client talks to the
  server over stdin/stdout.
- **Commands** take the same arguments after the alias, for example
  `jbang --quiet mail-mcp-server@igorolv/mail-mcp-server mail-sync work`.
- **The first start** downloads the jar, and possibly a JDK, so a client with a short startup
  timeout may report a failure once. Run the command in a terminal first, stop it with `Ctrl+C`,
  then register it.
- **Versions:** the alias names one released version; `jbang-catalog.json` in this repository is
  updated with every release. JBang caches what it downloads: if it keeps starting an older
  version, run `jbang cache clear`.

## Docker

The image `ghcr.io/igorolv/mail-mcp-server` includes Java and pandoc, and is published with every
release. Put `connections.json` in `~/.mail-mcp-server` on the host before running the container.
Mount that directory at `/data`; the server also keeps the local mail copy, index and logs there:

```powershell
docker run -i --rm -v "$HOME\.mail-mcp-server:/data" ghcr.io/igorolv/mail-mcp-server:latest
```

The same command is what an MCP client should launch: `-i` keeps stdin open for the stdio
transport. The jar remains the recommended way to run the server on Windows. In a container:

- **Passwords:** Windows Credential Manager is not available, and a `passwordCommand` program must
  exist in the image. Use a password in `connections.json` or a `${VAR}` passed with `-e VAR`; make
  the file readable only by you ([Passwords](connections.md#passwords)).
- **File permissions on Linux:** the server runs as user 10001. Add
  `--user "$(id -u):$(id -g)"` so that it can write to a directory you own.
- **Mail hosts** must be reachable from inside the container, including through your VPN: use the
  VPN address rather than `localhost`.
- **Commands** take the same arguments after the image name, for example `mail-sync work`. Keep the
  mount and `-i`. `gmail-oauth` opens a browser on your machine, so run it with the jar instead.

To build and run the local image from this checkout, use Docker Compose 2.24 or newer:

```powershell
docker compose build
docker compose run --rm -T mail-mcp-server
```

Compose mounts `~/.mail-mcp-server` at `/data`. Set `MAIL_MCP_HOST_DATA_DIR` to use another host
directory. If `connections.json` references environment variables, put them in a local `.env` file
next to `compose.yaml` (git ignores it). With `docker run`, pass `--env-file /path/to/mail.env` or
`-e VARIABLE` before the image name. The host data directory must be writable by the container user
(UID 10001).

An MCP client can launch either command. Keep `-i` for `docker run` and `-T` for Compose so the
client exchanges JSON-RPC over stdio without a pseudo-terminal. For example, Codex can launch the
local Compose service from any working directory with this configuration:

```toml
[mcp_servers.mail]
command = "docker"
args = ["compose", "-f", "C:/git/mail-mcp-server/compose.yaml", "run", "--rm", "-T", "mail-mcp-server"]
```

To build the image without Compose:

```powershell
docker build -t mail-mcp-server .
```

## Running by hand

```powershell
java -jar C:/tools/mail-mcp-server.jar
```

The server waits for MCP JSON-RPC on stdin; it writes nothing else to stdout. Logs go to stderr
and to `<data-dir>\logs\mail-mcp-server.log`. Running it by hand is mostly useful to see why a
client reports that the server failed to start: a malformed `connections.json` or an unset `${VAR}`
is reported there. Stop it with `Ctrl+C`.
