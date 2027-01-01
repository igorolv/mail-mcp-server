# docs/architecture-agent.md — source layout, technology and layer boundaries

Read this when locating code, adding a package, changing a dependency, or changing the server
transport and Spring wiring. Principles and data flow are in `docs/plan.md` section 3, the scope
of `0.1.0` in section 4, later improvements in GitHub issues, decisions in
`docs/decisions.md`. This file describes what exists.

## Implemented scope

The server has read-only EWS and IMAP sources, local message storage and conversion, a derived
Lucene catalog, ten MCP tools and five user-run commands. Real-mail verification results are
maintained in `docs/results.md`; pending checks and release scope are in `docs/plan.md` sections
2 and 4. The package table below describes the implementation; it is not a verification checklist.

`convert/PdfText`, `XlsxText`/`XlsText` and `PptxText`/`PptText` are adapted from redmine-mcp-server
`extraction/parser/{PdfTextParser,XlsxTextParser,PptxTextParser}.java` at commit `f62b3e5`.

Optional tool-output secret replacement is described in `docs/redaction-agent.md`. Optional local
embeddings (`embedding/`) add vectors to CHUNK documents and hybrid search; PII anonymization, MCP
resources and mail writing are not implemented; current boundaries are in `docs/decisions.md`.

## Transport and execution

`TransportSettings` runs after Spring loads configuration, via `META-INF/spring.factories`.
It selects web application type `none` for stdio or `servlet` for HTTP and sets the stdio
switch accordingly. A disabled MCP server never starts the web listener. The transport
does not override the protocol revision. `System.out` is the
JSON-RPC channel; use SLF4J instead. `logback-spring.xml` has only `FILE` and `STDERR` appenders,
and the HttpClient `headers`/`wire` loggers are `OFF` because they would print `Authorization`
headers. Both logging configurations keep the Angus/Jakarta Mail loggers off and log only errors
from PDFBox, FontBox, the POI Word 97-2003 and Visio parsers and POI's `POIDocument`: they warn
about damaged but readable files or a missing optional summary stream, and Word's
unsupported-field warnings quote document text.

`application.yml` selects Spring AI's `MODERN` server with the SDK's `StdioMcpTransport`
or Spring AI's WebMVC router on embedded Tomcat. `HttpTransportConfig` registers a servlet
filter ahead of MCP dispatch for every route. `HttpRequestGuard` checks the bound address
from Boot's `ServerProperties` at startup and validates requests for either revision.
See [HTTP access](security.md#http-access) for the policy. The three transport classes
are adapted from `C:\git\jdbc-mcp-server` at `c3f975b`.
The synchronous annotated tools run concurrently. Each request carries its own protocol
metadata. See [protocol compatibility](clients.md#protocol-compatibility) for client settings.
`JsonConfig.mcpServerJsonMapper` preserves explicit null map entries when the SDK's
`ToolsFeature` serializes structured results as text. The primary storage mapper stays separate.
`config/McpStdioConcurrencyTest` waits for two overlapping handlers before releasing them
and checks that all 24 requests receive exactly one response each.
`McpStdioServerTest` exercises discovery and all ten tools,
matches concurrent replies by ID and checks text against structured results. Its synthetic
rejected sign-in makes `sync` return before opening a mail source.
`McpHttpServerTest` uses the same fixtures over loopback HTTP with stdin closed.

The jar and Gradle commands use `MailMcpServerApplication.main`. For a CLI invocation Spring
registers the selected `CliCommand` alongside the same application class, with lazy bean creation.
`TransportSettings` detects that command class, disables the MCP server and web listener, and
selects `logback-cli.xml` (stderr only). Spring receives only the command name. The command gets
the remaining arguments verbatim and returns an exit code. The context closes before exit.
`mail-sync` runs synchronously and prints progress; MCP `sync` starts a daemon
platform thread through `SyncService` and returns at once.
`MailAnalyzeCommand` uses the shared Lucene analyzer without connections, an index,
pandoc or network access. Indexing, search and highlighting use the same per-field analysis.

## Tech stack and version sources

- **Java 25** toolchain (`build.gradle.kts`).
- **Spring Boot `4.2.0`**, **Spring AI `2.1.1`** MCP server (stdio and WebMVC) — decision П6.
  MCP Java SDK 2.2.1, Jackson 3 (`tools.jackson`) come transitively.
- **Apache HttpClient 5.6.5** classic — EWS transport with explicitly registered NTLM (П1).
- **Eclipse Angus Mail 2.0.5**, **Jakarta Mail API 2.1.5** — IMAP with implicit TLS (П3); also the
  MIME parser (`docs/mime-agent.md`).
- **Lucene Core 10.5.2** — derived catalog, NRT lookups and the per-connection write lock.
- **Lucene analysis-common, queryparser, highlighter 10.5.2** — field analyzers,
  `SimpleQueryParser` and `UnifiedHighlighter`, all on the catalog's version.
- **PDFBox 3.0.5**, **POI poi-ooxml and poi-scratchpad 5.4.1** — PDF, XLSX/PPTX text;
  HWPF/HSSF/HSLF for binary DOC/XLS/PPT, HSMF/HMEF for MSG/TNEF children and message text.
- **ONNX Runtime GPU `1.20.0`**, **DJL Hugging Face tokenizers `0.40.0`** — in-process local
  embeddings on CPU and optional NVIDIA CUDA; the runtime artifact bundles native libraries for
  Windows and Linux x64 only. Versions match `lucene-rag-server` at `644ddad` (RT-14).
- StAX from the JDK for SOAP; no generated EWS classes, no `ews-java-api`.
- **Gradle 9.8.2** wrapper with the version catalog `gradle/libs.versions.toml`.

Pandoc is required for sync/reprocessing/reindexing (see [settings](clients.md#processing-settings)); `Pandoc` runs one sandboxed process per
body or supported attachment conversion. PDFBox and POI run in-process, without the sibling
parser framework. Do not add Mime4j, jsoup, SQLite or any other library the plan
does not name (`docs/decisions.md` section 1).

If you change a dependency, update `libs.versions.toml`, not the build script.

## Source layout

The package root is `mail.mcp` (deliberately without a company or account name, see `AGENTS.md`).
There is no `service/` layer. Dependencies flow downward only:

```
tools/ ──► sync/SyncService ──► sync/ ──► source/ (MailSource; ews/, imap/)
  │                                ├────► mime/, convert/
  │                                ├────► store/, index/
  │                                └────► embedding/
  ├──────────────────► store/, index/          (committed tool readers)
  └──────────────────► embedding/                (query vectors for hybrid search)
index/ ──► store/                              (reconciliation)
       └─► mime/                               (read-only snippet attachment enumeration)
connections/ ──► source/                        (builds lazy MailSource session factories)
embedding/ ──► model/                           (local catalog, files, ONNX session, vectors)
model/   — shared disk and catalog records
api/     — MCP wire records returned by tools
config/  — Spring configuration, properties, MCP transport and HTTP checks
cli/ ──► sync/, connections/, source/, store/, index/, embedding/  (Spring-managed commands)
```

`config/` wires the shared `EmbeddingService` bean (`MailMcpProperties.embeddingService()`), which
is used by `SearchTools`, `SyncService` and the CLI commands; `embedding/` does not depend on
`config/` or `tools/`.

### Existing packages

| Package | Responsibility | What goes here |
|---|---|---|
| `MailMcpServerApplication` | Entry point. Empty apart from command dispatch. | Nothing else. |
| `config/` | Spring wiring. | `MailMcpProperties` (`mail-mcp.*` including embedding model/device), `ConnectionsConfig` (loader + registry beans and download limits), `JsonConfig`, `SyncConfig` (hybrid search options, indexing options, Pandoc locator, embeddings and background sync), `TransportSettings`, `HttpTransportConfig`, `HttpRequestGuard`. |
| `connections/` | The connections file and the registry. | `ConnectionsFile` (JSON shape), `ConnectionsLoader`, `ConnectionDefinition`, `EnvironmentPlaceholders`, `Secret` (literal, `WindowsCredential` or `PasswordCommand`, asked for only at sign-in), `SecretUnavailableException`, `ConnectionType`, `AuthKind`, `ConnectionRegistry`, `MailConnection`, `MailConnectionFactory`. `MailConnection.openSource()` supplies a fresh lazy IMAP or EWS session, owned by its caller. |
| `source/` (root) | Common mailbox session contract. | `MailSource`, `RemoteFolder`, `FolderChanges`, `RemoteMessageInfo`, `Downloaded`, `MessageUnavailableException` (GONE/TOO_LARGE leaves the session usable). |
| `source/ews/` | Read-only EWS source and thin client. | `EwsMailSource`, `EwsClient`, `EwsOperation` (allow-list), `EwsXml` (envelope, parser settings), `EwsResponseReader` (StAX), `EwsTransport` + `HttpClient5EwsTransport`, result records (`EwsFolderNode`, `EwsFolderPage`, `EwsSyncPage`), `Ews*Exception`. See `docs/ews-source-agent.md`. |
| `source/imap/` | Read-only IMAP source and client. | `ImapMailSource`, `ImapClient` (one session across folders/downloads), `ReadOnlyImapStore` (wire command guard), `ImapSettings`, `ImapFolderInfo`, `FolderUids`, sanitized `ImapException`. See `docs/imap-source-agent.md`. |
| `source/oauth/` | Provider-independent OAuth components. | `OAuthLoopbackReceiver` and sanitized `OAuthException`. No provider endpoints, settings or provider-specific messages. |
| `source/oauth/google/` | Google Desktop OAuth and refresh credentials. | All `Google*` classes and the package-private `OAuthJson` helper. Depends on shared `source/oauth/` components. See `docs/gmail-oauth-agent.md`. |
| `model/` | Shared disk records and lifecycle. | `MessageState`, `MessageMeta`, `MessageFingerprint`, `LocalFolder`, `MailMessage`, `Address`, `AttachmentInfo`, `MessageCard`, `MessageCopy`, `SearchHit`, `SearchResults`, `ThreadResults`, `FolderProgress`, `SyncStatus`, one type per file. |
| `store/` | Local message directories and metadata. | `MessageStore`: UUID paths, atomic `meta.json`, `folders.json` and `sync-status.json`, listing and deletion. See `docs/storage-agent.md`. |
| `index/` | Derived Lucene catalog and committed readers. | `MailIndex`: schema 6, MESSAGE metadata and CHUNK passages with optional cosine vectors, `vectorVersion` commit data, NRT key/ref/`stableId` lookups, `IndexedObservation` for sync comparisons, commit and reconciliation; `IndexLockedException` and `VectorVersionMismatchException`. `MailAnalyzers` shares per-field analysis, `SearchField` defines groups. `MailIndexReader` reads committed counts, sorted cards, lexical/hybrid scored search hits without the writer lock. Package-private `SearchSnippets` highlights lexical passages or renders safe semantic context after paging. See `docs/storage-agent.md`. |
| `embedding/` | Optional local ONNX models and vectors. | `ModelCatalog` (built-in `user2-small` entry and manual `model.json` parsing/validation), `ModelSpec`, `ModelFiles` (pinned downloads, locks, verification and atomic replacement), `OnnxDevice`, `EmbeddingBackend`, `OnnxEmbeddingModel` (CPU/CUDA session, tokenizer limits, pooling/normalization), `EmbeddingService` (shared lazy process session, indexing runs, formatting, inference lock, per-message failure), exceptions and `EmbeddingStats`. See `docs/search.md#search-modes` and `docs/clients.md#environment-variables`. |
| `tools/` | Thin `@McpTool` adapters, Spring `@Service` beans. | `ConnectionTools` (`listConnections`), `SyncTools` (`sync`, `syncStatus`), `MailTools` (`listFolders`, `listMessages`, `getMessage`, `getAttachment`), `SearchTools` (`search`, `summarizeSenders`), `ThreadTools` (`getThread`), `ToolLogger`. |
| `api/` | Stable MCP response records with `@Schema`. | Discovery, sync start/status, folder/message pages, body chunks, attachment references, `SearchResult`, `SearchHitInfo`, `GetThreadResult`, `ThreadMessageInfo` and `MessageCopyInfo`. Never expose `source/` or `model/` records or settings here. |
| `sync/` | One synchronization run and local conversion. | `SyncRunner`, `SyncListener`, `SyncPhase`, `MessageProcessor`, `Processed`: report stages to the status file and a listener; reconcile by state/identity, discover all folders and metadata, reuse unique apparent moves before unmatched removals, download/convert with periodic commits, save all cursors after all changes commit. Caller owns the source and writer. `SyncService` owns background runs, `SyncStart` their immediate result; `SyncErrors` shares fixed CLI/status failure messages. |
| `cli/` | User-run commands implementing `CliCommand`. | `GmailOAuthCommand`, `MailSyncCommand`, `MailReprocessCommand`, `MailReindexCommand`, `MailAnalyzeCommand`. The three writer commands check pandoc before the index or sign-in; analysis runs independently; source closes before the index. Reprocessing and reindexing use local mail only. |
| `mime/` | Local MIME and container reading. | `MimeReader`, `ParsedMessage`: decoded headers, selected body and MIME attachment files. `Containers` coordinates breadth-first EML/ZIP/MSG/TNEF expansion; package-private `MsgReader`/`TnefReader` enumerate immediate children using POI. See `docs/mime-agent.md`. |
| `convert/` | Body and attachment text. | `Pandoc`, `PandocException`: sandboxed process per conversion; `AttachmentText` dispatches formats. `MarkdownChunker` splits each converted source in memory. `PdfText`, `XlsxText`/`XlsText`, `PptxText`/`PptText` adapt sibling extraction methods; `DocText` uses HWPF `WordExtractor`. |
| `redaction/` | Tool-output text only. | `SecretRedactor`: offline detectors and merged replacement; wired by `config/RedactionConfig`. Never called by storage, index writers, MIME parsing, conversion or synchronization. |

Implementation details are maintained by topic:

- Search snippets, conversation traversal, copy grouping and the MCP contract:
  [tools-agent.md](tools-agent.md); index fields and committed readers:
  [storage-agent.md](storage-agent.md).
- Move matching by provider `stableId` or metadata heuristic, observation updates, cursor commits
  and interrupted-run reconciliation: [storage-agent.md](storage-agent.md).
- MIME/container enumeration, conversion and extracted filenames: [mime-agent.md](mime-agent.md).
- Output filtering and its order relative to paging/highlighting: [redaction-agent.md](redaction-agent.md).

### Planned packages

No additional packages are needed for the current step. Add packages only in the step that
needs them and register them above. Attachment converters live in `convert/`.

## Rules for new code

- Every tool except `listConnections` takes a required `connection` argument resolved through
  `ConnectionRegistry` name/definition lookups (source resolution only for sync); there is no
  default connection and no cross-mailbox call.
- Tools return `api/` records; connection credentials, hosts and logins are not returned. Mail
  content and local paths to message files may be returned (`docs/tools-agent.md`). Optional output
  filtering applies to human-readable response text, not original paths or lookup identifiers.
- Anything that reaches a mail server goes through `source/`; only allow-listed EWS operations
  exist (`EwsOperation`). Adding one needs a decision in `docs/decisions.md`.
- Follow the boundaries and approved exceptions in `docs/decisions.md` section 1; do not add
  safeguards that the task does not require.
- Code copied from sibling projects names its source and commit in the class Javadoc (П5).
- Keep OAuth provider implementations in `source/oauth/<provider>/`. Shared `source/oauth/`
  components must not import provider packages or mention a provider in their messages. Add a
  new provider package when it is implemented; do not introduce an unused provider framework.

Resources: `application.yml` (defaults and env overrides), `models/user2-small/model.json` (bundled descriptor),
`logback-spring.xml`,
`logback-cli.xml`. Tests mirror the main packages; synthetic EWS responses live in
`src/test/resources/ews/`, mail fixtures in `testdata/`.
