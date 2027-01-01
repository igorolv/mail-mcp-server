# docs/build-config-agent.md — build, tests, configuration and the connections file

Read this before building, running tests, adding a setting, changing the connections file format
or changing a user-run command. The user-facing descriptions are the single source for formats,
output and exit codes; this file covers the implementation and the rules for agents:

- connections file fields, password sources, provider setup, validation:
  [connections.md](connections.md);
- user-run commands, their output and exit codes: [commands.md](commands.md);
- client registration and environment variables: [clients.md](clients.md);
- search syntax and analysis: [search.md](search.md).

When you change behavior those documents describe, update them in the same change.

## Build, run, test

Always use the Gradle wrapper (`gradlew.bat` on Windows PowerShell, `./gradlew` elsewhere). The
build needs a JDK 25 toolchain; Gradle downloads one through the `foojay-resolver-convention`
plugin when none is installed (`api.foojay.io` must be reachable then), or point `JAVA_HOME` at a
local JDK 25.

```powershell
.\gradlew.bat build        # compile + tests + bootJar -> build\libs\mail-mcp-server.jar
.\gradlew.bat test         # all tests; none needs a network or a mail server
.\gradlew.bat bootJar      # only the runnable jar
.\gradlew.bat clean
```

The version is in `gradle.properties`; `processResources` writes it into `application.yml`, and the
MCP server reports it. `.github/workflows/ci.yml` builds on Linux and Windows on every push to
`main`. Pushing a tag `v<version>` runs `.github/workflows/release.yml`, which builds with
`-Pversion=<version>` and publishes the jar with the notes in
`.github/release-notes/v<version>.md`; add that file before tagging. The same workflow pushes the
`Dockerfile` image to GHCR, with the version passed as build argument `MAIL_MCP_VERSION`, and
publishes `server.json` to the official MCP Registry with that version stamped in. User-facing
Docker use is in [clients.md](clients.md#docker). The `Dockerfile` builds `bootJar` with Java 25 in
a separate stage and runs it with Java 25, pandoc and UID 10001. `compose.yaml` builds the same
image locally and bind-mounts the host data directory at `/data`. For packaging changes, build the
image and verify MCP initialization and tool discovery through `docker compose run --rm -T`, using
a synthetic connections file in the mounted directory. For a tag without a `-`, a last job rewrites
the jar address in `jbang-catalog.json` to that release and pushes the file to `main`; JBang use is
in [clients.md](clients.md#jbang).

Tests never contact a real mail server. `HttpClient5EwsTransportTest` runs a fake EWS endpoint on
`127.0.0.1` that answers with a synthetic NTLM challenge; `McpStdioServerTest` starts the server in
a child JVM and talks JSON-RPC over its stdin/stdout. `ImapClientTest` uses a plain loopback fake
IMAP endpoint; production always uses verified implicit TLS. Do not add tests that sign in to a real
mailbox (`AGENTS.md`, invariant 3).

To smoke-test the default stdio server without an MCP client: run `java -jar build\libs\mail-mcp-server.jar`;
it waits for JSON-RPC on stdin. Logs go to stderr and to
`<data-dir>\logs\mail-mcp-server.log`.

## Server settings

[Processing settings](clients.md#processing-settings) bind directly from the `mail-mcp` tree.
`SyncConfig` supplies the same `IndexingOptions` and Pandoc locator for each writer. `ConnectionsConfig`
passes a single message byte limit to both providers. Search settings bind to `HybridSearchOptions`.
`ModelCatalog` reads the packaged `models/user2-small/model.json` and manual files with the same parser.
Only the packaged descriptor can supply the download repository, revision and file pins.


Transport settings apply only in server mode. `TransportSettings` reads
`MAIL_MCP_TRANSPORT` via `mail-mcp.transport`. Boot binds the HTTP address and port
through `server.*`, and `HttpTransportConfig.HttpProperties` binds the token and allow
lists through `mail-mcp.http.*`. The user-run commands ignore these settings.
See [client settings](clients.md#environment-variables) for all transport variables.

Bound from `mail-mcp.*` in `application.yml` into `config/MailMcpProperties`:

| Environment variable | Default | Meaning |
|---|---|---|
| `MAIL_MCP_DATA_DIR` | `%USERPROFILE%\.mail-mcp-server` | Root of local data: `<data-dir>\<connection>\`, `logs\` |
| `MAIL_MCP_CONNECTIONS_FILE` | `<data-dir>\connections.json` | The connections file |
| `MAIL_MCP_REDACT_SECRETS` | `false` | Optional secret replacement in tool response text; restart to apply. CLI output and local data stay unfiltered. See `docs/redaction-agent.md`. |
| `MAIL_MCP_EMBEDDING_MODEL` | `user2-small` | Local embedding model: built-in `user2-small`, a valid single-segment manual id under `<data-dir>/models/<id>/`, or `none`. Omission selects `user2-small`; invalid blank/path ids fail clearly. Changing model, enabling/disabling or changing `vectorVersion` requires explicit `mail-reindex <connection>`. |
| `MAIL_MCP_ONNX_DEVICE` | `auto` | `auto` (CUDA device 0 if available and initializes, otherwise CPU fallback), `cpu`, `cuda` or `cuda:<id>`. Device choice never changes `vectorVersion`; only the device change needs no rebuild. |

The selected model is shared across connections in one process and loaded lazily on first indexing
or hybrid query, never at startup or by a lexical read. `user2-small` (`Pood666/USER2-small` @
`d89a03d851150c462f6db888b81d3b8d9aa0e7f3`, verified against `deepvk/USER2-small`,
`vectorVersion=user2-small-v1`, `maxTokens=4096`, prefixes `search_query: ` / `search_document: `,
`sentence_embedding` + L2 norm, CPU batch 1 / CUDA batch 4) downloads only missing or corrupt pinned
files on first indexing under `<data-dir>/models/user2-small/`. A manual model requires `model.json`
(`vectorVersion`, `maxTokens`, optional `queryPrefix`, `passagePrefix`, `pooling` `"mean"`/`"cls"`,
optional `cpuBatchSize` default 1 and `cudaBatchSize` default 4), `model.onnx` (with any external
weight files) and `tokenizer.json`, and never downloads. Downloads and first loads are SHA-256
verified; indexing takes a file lock and replaces a corrupt built-in file only after verifying a
fresh download.

Before publishing a loaded session, `EmbeddingService` checks the output dimension against
Lucene's `KnnVectorsFormat.DEFAULT_MAX_DIMENSIONS`. Only a dynamic output shape needs one
synthetic probe at load time. Native linkage failures follow the model-unavailable path.
Shutdown marks the service closed and waits for the current batch under the inference lock.
Waiting batches check that flag after acquiring the lock.

CPU inference uses the RT-14 thread limit
`Math.max(1, Math.min(4, availableProcessors / 2))` and `interOpNumThreads = 1`.
`onnxruntime_gpu:1.20.0` bundles Windows and Linux x64 natives only; CUDA is optional and needs an
NVIDIA-capable platform. Unit tests use fake backends and loopback downloads; the real-model test
`LocalEmbeddingTest.checksSelectedCpuModel` is opt-in via
`MAIL_MCP_TEST_EMBEDDING_MODEL_DIR` pointing at locally downloaded `user2-small` files (no test
downloads weights).

Add settings to `MailMcpProperties` or its nested records, put defaults under `mail-mcp:`
in `application.yml` and document them in `docs/clients.md`. Both CLI and server use Spring binding for these settings.
Never hard-code `~/.mail-mcp-server`. Use `resolvedDataDir()`. Tests use `@TempDir`, never the
developer's home directory.

## The connections file

Modeled on jdbc-mcp-server `docs/connections.md` @ `c2c4362`. Read once by
`connections/ConnectionsLoader` at server startup or when a CLI command selects a connection.
`ConnectionsLoaderTest` covers the format. To add a key, extend
the loader and `ConnectionDefinition`, add a test, and add a row to "Connection fields" in
`docs/connections.md`.

Validation has two levels, listed in `docs/connections.md`, "Configuration errors": problems
that make the whole file unusable stop startup; problems of one entry become its `configError`
in `listConnections` and leave the other connections working. Unknown keys and keys of the other
type are logged as warnings and ignored.

Rules for agents:

- Agents must not open, modify or append to the user's real connections file, and must not ask
  for it in chat. Use synthetic files for checks.
- Passwords are masked in `toString` of `EwsSettings` and `ImapSettings`, never logged and never
  returned by a tool. Keep it that way for every new secret-bearing field.
- Placeholder references are optional; a literal password in the owner-only external file is
  supported by the loader too.

### Password sources

`connections/Secret` is a literal (including a resolved `${VAR}`), a `WindowsCredential` or a
`PasswordCommand` (plan.md 3.1; decisions Д22, Д28). The last two are asked for only at sign-in:
`HttpClient5EwsTransport` sets credentials before its first request, IMAP asks on connect, so
opening a source session does not run them. The value is kept in the process; a rejected sign-in
drops it (`SyncService`). A failure to obtain it is a `SecretUnavailableException` with a fixed
message: no credentials were sent, so `signInRejected` stays false, MCP `sync` may start again
and `mail-sync` exits 2.

**`WindowsCredential`** reads a generic credential with `CredReadW` through the Java foreign
function API: no PowerShell, script or external program. The blob is decoded as UTF-16LE, as
Credential Manager stores it; trailing NUL characters are removed. A missing credential, an empty
password or an odd-length blob is a `SecretUnavailableException`. The jar manifest has
`Enable-Native-Access: ALL-UNNAMED`, so `java -jar` prints no restricted-method warning; tests and
the `mailSync` Gradle task pass `--enable-native-access=ALL-UNNAMED`. On platforms other than
64-bit Windows the key makes the entry unusable.

**`PasswordCommand`** runs the configured array without a shell. In the server the program gets
no input (end of file at once), 60 seconds, and its error output goes to the log only,
shortened. In `mail-sync` it inherits the user's terminal and gets 5 minutes. A nonzero exit code,
a timeout, a program that cannot start or output that breaks the rules in `docs/connections.md`
ends the run with the fixed message, never including the program's output.

## Search analysis

`cli/MailAnalyzeCommand` tokenizes and lowercases each argument,
then uses the shared Russian body analyzer to show stems and stop words. It needs no
connections file, index, pandoc or network access.

## User-run commands

Output, exit codes and when to run each command: `docs/commands.md`. All commands dispatch from
`MailMcpServerApplication.main` through the same Spring application as the server
(`docs/architecture-agent.md`). The commands obtain the shared registry through `ObjectFactory`
after argument validation. Only `mail-sync` enables terminal access for password commands.

### mail-sync

Run by the user only: `cli/MailSyncCommand` signs in to one real mailbox. The connection name is
required. Gradle alternative: `.\gradlew.bat mailSync --args="mailru"`.

One run uses one lazy source session and one Lucene writer. It takes the writer lock before any
mailbox request, reconciles disk and index (every meta.json only when the previous run did not
complete; otherwise directory keys only, Д30), and discovers changes and metadata for
all included folders before removals. Unique apparent moves reuse saved content with the same
UUID and paths; unmatched vanished folders/messages are removed locally. New messages download
as `message.eml` and `meta.json`, with periodic index commits. New/retained folder
identities keep old/null cursors and vanished entries until all planned changes commit, then one
folders-file replacement saves all new cursors. Messages remain `converted` after MIME parsing,
attachment saving and body conversion; download or conversion failures get `state=failed` and
are not retried. Pandoc is checked before the index or mailbox is opened.

`SyncRunner` atomically writes `sync-status.json` before work, after folder progress and on
completion/failure. A rejected sign-in sets `signInRejected`; MCP `sync` then refuses starts
until a successful `mail-sync` clears the flag. MCP `sync` runs the same runner in the
background; the CLI remains synchronous. See `docs/tools-agent.md` for status fields and
cross-process reading, `docs/storage-agent.md` for move matching and reconciliation.

Each run reads identity metadata only for new messages, in batches of at most 100, without
MIME/body retrieval; read/star of known messages comes with the folder changes (Д29). Flag-only
changes and reused moves increase no counter and preserve content, state/error and download time.

Rebuilding an incompatible index prints progress every 100
messages, like `mail-reindex`; the MCP `sync` tool updates `syncStatus` progress instead. With vectors enabled the
selected model is prepared before the mailbox is contacted and the run prints an
`Embedded <N> chunks (<M> truncated)` line; a vector version mismatch refuses the run before
signing in. Batch lines are cumulative;
the result sums only completed folder lines, including folders deleted locally. Configuration
and unexpected local details stay off stdout: the result line names only the exception class, and
the stack trace goes to stderr (`SyncErrors.needsStackTrace`). An IMAP failure also prints one WARN line to stderr
with the failed operation and exception class names, never server text
(`docs/imap-source-agent.md`, "Failure diagnostics"). EWS failures print only these lines,
without the host or server message:

```text
RESULT: FAILED (EWS sign-in rejected; check the connection locally before the next run)
RESULT: FAILED (EWS connection failed: <kind>; <hint>)
RESULT: FAILED (EWS error: <code>)
```

A connection failure (`EwsTransportException`) names its kind from the cause chain; the texts are
listed in `docs/commands.md`, `mail-sync`. Otherwise `<code>` is the response code for an EWS error
response or SOAP fault when present, or the exception's simple class name. No EWS failure is
retried, including `ErrorServerBusy`.

### mail-reprocess

`cli/MailReprocessCommand` converts local messages offline and never constructs a mailbox
connection or signs in. Gradle alternative: `.\gradlew.bat mailReprocess --args="mailru"`.
The configured Pandoc executable is required even for plain text messages.
It is checked after configuration/selection and before the Lucene writer is opened.

The command processes sorted message keys with both metadata and `message.eml`, including
previous conversion failures. Download failures without MIME and incomplete directories stay
unchanged on disk. Failed metadata-only entries remain indexed without increasing the
processed counter. With vectors enabled it refuses a vector version mismatch before modifying the
index, prepares the selected model before opening the writer, embeds converted messages, and
prints an `Embedded <N> chunks (<M> truncated)` line; an isolated message embedding failure keeps
its lexical chunks. The command replaces extracted attachments, writes converted or failed
metadata and replaces the indexed chunks. It commits at the configured interval and at the end.
Distinct failure reasons are printed in descending count order
(ties by reason). Conversion uses one sandboxed pandoc process per HTML body, no retries or
timeout; see `docs/mime-agent.md`. Pandoc-dependent tests use a shared availability helper and
skip when it is absent.

### mail-reindex

`cli/MailReindexCommand` rebuilds one connection's index from local disk, without creating a
source or contacting a mailbox. Gradle alternative: `.\gradlew.bat mailReindex --args="work"`.
The configured Pandoc executable is checked before opening or recreating the index.

The command prepares the selected embedding model before recreating the index, so a model failure
leaves the usable index in place, then forces recreation in place with the expected vector version
and calls `SyncRunner.restore`. Converted messages
are rebuilt from originals without rewriting them or their metadata. Downloaded messages
finish processing. Failed messages get metadata only. Incomplete directories are removed.
With vectors enabled chunks are embedded per message through the same path as sync and an
`Embedded <N> chunks (<M> truncated)` line is printed; a full rebuild is the explicit way to
vectorize an archive or change the model/vector version. The index commits at the configured interval and at
the end. See [storage](storage-agent.md#lucene-catalog-and-reconciliation)
for index compatibility. The result counts all indexed messages, including failed
metadata entries.

Old-schema indexes also recreate automatically when a writer opens during sync; until then,
search, listMessages and getThread ask for reindexing. A vector version mismatch on a current
schema is never rebuilt automatically: sync and `mail-reprocess` refuse it before modifying the
index or signing in, and lexical reads stay available until the explicit rebuild. Reader tools
never initiate a rebuild or load/download model files.
Saved read/star observations survive the offline rebuild; old metadata without flags remains
unknown until a user-requested sync.

### gmail-oauth

`cli/GmailOAuthCommand` obtains initial consent through the system browser, PKCE and a local
callback. Implementation, security and lifecycle rules: [gmail-oauth-agent.md](gmail-oauth-agent.md);
the user's Google Cloud setup: `docs/connections.md`, "Gmail". Only the user runs real
authorization and sign-in; agents may run `gmail-oauth --help`.

For a personal Gmail mailbox the simpler default is an app password kept in Windows Credential
Manager or a password manager: no Google Cloud project, no repeated consent while the OAuth app
is in Testing and no token file. The OAuth refresh token remains a plaintext owner-only file.

## Synthetic data sets

`testdata/mime/` has 20 MIME cases, `testdata/redaction/` has 256 detector cases and 8 mixed
documents, and `testdata/search/` has 48 messages with 80 control queries. Each directory has an
English README, JSON expectations and a complete manifest. Research reports are in
`docs/research/RT-11-synthetic-mime.md`, `RT-12-redaction-samples.md`, `RT-13-search-queries.md`.
Helper generators/validators stay under ignored `testdata/.work/`; only data is tracked.
They feed `MimeReaderTest`, `SearchControlSetTest` and `SecretRedactorTest`. The latter checks
all 256 cases and eight mixed documents against the secrets-only output policy; PII is unchanged
and two incomplete PEM examples intentionally differ from the old expectations. See
`docs/redaction-agent.md`.
