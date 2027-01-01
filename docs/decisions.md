# mail-mcp-server — decisions

Current user decisions and boundaries that a change cannot cross without a user decision.
Revised decisions are replaced by their final versions; history is in git. The server design is
in [plan.md, section 3](plan.md#3-design) and `docs/*-agent.md`, version scope in
[plan.md, section 4](plan.md#4-version-010), and later improvements in GitHub issues.

## 1. What requires a user decision

Do not add:

- shared parsing budgets, counters or deadlines, or a separate parsing process. Exception:
  approved container expansion limits (`docs/mime-agent.md`, decision Д10 in section 2):
  per-message constants, without settings or a shared budget object;
- SQLite or another database alongside the index;
- states beyond `downloaded`/`converted`/`failed` with a reason;
- custom HTML-to-text conversion or charset guessing;
- a fallback for missing pandoc;
- automatic sign-in retries or mailbox writes;
- speculative safeguards that the task does not require.

## 2. Current decisions

User decisions only. Rows are in date order; unconfirmed agent proposals are listed separately
in section 3.

| Date | Decision | Reason |
|---|---|---|
| 2026-10-24 | Build our own server following redmine-mcp-server | Need attachment search, a local index and, later, a secret filter |
| 2026-10-24 | Keep real hosts, domain and login out of the repository; use placeholders in documents | The repository is public on GitHub |
| 2026-10-24 | Agent instructions are in `AGENTS.md` and `docs/*-agent.md`; all project documentation is in English (language scope updated on 2026-10-28) | Other models also carry out tasks; the user requested English project documentation |
| 2026-10-24 | Several mailboxes: a connections list in a separate file, following jdbc-mcp-server; EWS and IMAP sources | Corporate Exchange, Gmail and Mail.ru; credentials outside the project |
| 2026-10-24 | Every tool except `listConnections`, including search, requires `connection`; no cross-mailbox search in one call | As in jdbc-mcp-server |
| 2026-10-24 | П1. EWS client: our own thin SOAP layer on StAX; transport: Apache HttpClient 5 with NTLM explicitly enabled | `ews-java-api` is abandoned; 10 read operations are needed (RT-02, RT-03) |
| 2026-10-24 | П2. Message key: a local UUID; remote reference, `Message-ID` and SHA-256 stored separately | `ItemId` changes on moves; `Message-ID` is not unique |
| 2026-10-24 | П3. IMAP through Angus Mail: Mail.ru uses an app password; Gmail uses an app password or OAuth2 (since 2026-10-25) | One source for both mailboxes |
| 2026-10-24 | П4. Read-only at protocol level; IMAP `CLOSE` is allowed (2026-10-25) | Other servers' "read-only" implementations sometimes write flags; `CLOSE` after `EXAMINE` deletes nothing |
| 2026-10-24 | П5. Copy and adapt sibling project code, citing the project and commit | A shared library is premature |
| 2026-10-24 | П6. Java 25, Spring Boot `4.2.0`, Spring AI `2.1.1` | The 2.1 line was chosen deliberately |
| 2026-10-24 | П7. Short cards in lists and search; message and attachment content through separate, chunked calls | An approach from the best servers studied (RT-01) |
| 2026-10-24 | П9. Search: Lucene 10.x, `RussianAnalyzer`, a separate English field, unstemmed fields for addresses and filenames | SQLite FTS5 has no Russian stemmer (RT-06) |
| 2026-10-24 | П12. Embeddings are outside the MVP. See Д42 for the planned optional vector search | BM25 is enough to start (RT-07) |
| 2026-10-24 | П13. Mail access through tools only; MCP resources `mail://<connection>/message/<key>` and `resource_link` in responses (Д14) rejected (2026-10-27) | Client resource support is incomplete (RT-10), and `resource_link` support is unconfirmed; tools already read messages and attachments in chunks with secret filtering; users do not know message keys, making manual attachment inconvenient; `resources/read` returns the whole object and would need its own limits and filter |
| 2026-10-25 | Implement Gmail OAuth2 | User decision |
| 2026-10-25 | No SQLite: metadata in `meta.json`, cursors in `folders.json`, Lucene for both catalog and search | A database is unnecessary |
| 2026-10-25 | Keep `message.eml`, `meta.json` and original attachments in a directory per message. File paths may be returned to the model | File links let agents work with the originals |
| 2026-10-25 | Sync only on request, without a depth parameter: everything first, then incremental | User decision |
| 2026-10-25 | MIME parsing through Angus Mail; no separate parsing process or shared limits across the nesting chain; offline parsing from `d6534ca` reverted | Unnecessary complexity |
| 2026-10-25 | Pandoc is required; PDF, XLSX and PPTX use PDFBox and POI from redmine-mcp-server | Pandoc cannot read PDF or Excel |
| 2026-10-26 | Д6: the optional filter replaces secrets only in tool responses; downloads, disk and index remain unchanged, and original paths remain available | Protection against accidental context exposure, not intentional extraction; the user authorized implementation and detail choices without questions |
| 2026-10-26 | The draft is complete; next: polish and improvements | User decision |
| 2026-10-26 | No filename substring search | Searching filename parts is enough |
| 2026-10-26 | Д10: files from attached messages and archives are ordinary message attachments (a flat list in `attachments/`, with a `parent` field). Expansion limits: container depth up to 5, archive entry up to 20 MiB, up to 1000 extracted files and 256 MiB per message | Documents inside archives must be searchable; limits protect against ZIP bombs and self-nested archives |
| 2026-10-27 | Д8: detect moves without downloading using a `Message-ID` and metadata heuristic; no strict SHA-256 match against remote MIME is required | The user chose avoiding downloads and accepted a heuristic; current sources do not obtain remote SHA-256 |
| 2026-10-27 | Д12: irregular forms only through an optional user `word-forms.txt` in the data directory, shared by all connections; no built-in list in the jar, no Hunspell; single-word synonyms in groups are allowed; include `mail-analyze` immediately | The user or agent edits the list; personal words stay out of the public repository; behavior is unchanged without the file |
| 2026-10-27 | Д22: optional `passwordCommand` (password managers) instead of a password in the file; obtain its result on first sync and keep it in process memory; plaintext passwords and `${VAR}` remain supported. Gmail refresh token is separate; an app password is the default for personal Gmail | Some users prefer a password in a file, others need a password manager; non-Windows platforms may be supported later; frequent syncs must not prompt for unlocking every time |
| 2026-10-27 | Д28: Windows Credential Manager through a built-in `windowsCredential` key (Java foreign function API), replacing a long `passwordCommand` with a script; remove the script | The long PowerShell invocation is inconvenient; built-in reading depends on neither repository path nor PowerShell |
| 2026-10-27 | Accept IT-14/IT-15 (EML/ZIP/MSG/TNEF) and IT-16 (DOC/XLS/PPT text) through offline verification after review fixes; do not record reprocessing or real-data check results yet | The user accepted the improvements; existing-data checks have not run yet |
| 2026-10-27 | Skip unparsed IMAP metadata responses: message metadata stays unknown, sync continues, log a counter | The first Mail.ru run with a metadata pass failed on the first batch; one unusual message must not stop mailbox sync |
| 2026-10-28 | Д29: identity metadata only for new messages; flags of known messages come with folder changes (IMAP `FLAGS` in the UID listing, EWS `ReadFlagChange`/`Update`); obtain missing fingerprints of removed messages from `message.eml` headers, without a one-time server pass | A full pass cost 48.6 s per EWS run and over an hour for Mail.ru; Д8 was not supposed to slow ordinary sync |
| 2026-10-28 | Д30: a run without changes does not read every `meta.json`: full index reconciliation only after an incomplete run; flags and move uniqueness use the index. Target: a couple of seconds for a run without changes | After Д8 and flags, every run read all `meta.json` files 2–3 times; otherwise revert Д8 and flags (user decision) |
| 2026-10-28 | First published version: `0.1.0`, Apache 2.0 license (Д18) | As in jdbc-mcp-server; dependencies are release candidates and some real-mail checks are still pending |
| 2026-10-28 | Separate documents: `plan.md` for status, pending checks, principles and version scope; `results.md` for real-mail checks; `decisions.md` for decisions; user documents: `docs/connections.md`, `clients.md`, `commands.md`, `search.md`, `security.md`; `docs/*-agent.md` describes internals and links to user documents | The plan had grown and duplicated engineering documents; the first release needs user documentation |
| 2026-10-28 | Translate project documentation into English and use English for future documentation changes | User request |
| 2026-10-28 | Д7: increase the shared IMAP partial MIME block from 16 KiB to 256 KiB; accept IT-26 after the user-run Gmail check | Sequential network waits dominate Gmail downloads; the observed intervals improved from 21.9 to 37.9 messages/min. Keep streaming, byte limits, read-only commands and one connection |
| 2026-10-28 | Д7: Gmail identity and labels are provider-neutral outside `source/imap/`: Gmail `X-GM-MSGID` and RFC 8474 `EMAILID` (Д33) can fill `stableId`, while Gmail labels, Outlook categories (Д31) and non-Gmail IMAP keywords (Д32) can fill `labels`, without a contract or schema change. `stableId` reuse runs in the existing move-matching pass under its uniqueness rule | Review of IT-27: Outlook and IMAP have the same concepts; `meta.json` and the MCP contract are costly to rename after `0.1.0` |
| 2026-10-31 | Scope of `0.1.0`: Д18 (publication), Д7 (Gmail, checked on a real mailbox), Д31 (Outlook categories as labels), Д32 (non-Gmail IMAP keywords as labels) and Д33 (RFC 8474 `EMAILID` as `stableId`). Of the pending checks, only the container/legacy Office `mail-reprocess` check on `work` and `mailru` is required before publication | User included Д31–Д33 from the backlog; the earlier scope decision is revised |
| 2026-10-31 | Parse `Content-Disposition` leniently (`mail.mime.contentdisposition.strict=false`) and map the declared label `cp-1251` to `windows-1251`. UTF-7 bodies and a `Content-Type` without `;` before its parameters still fail the message | Of 24 failed Mail.ru messages in a user-run count, 16 had an unparsable `Content-Disposition` (15 the encoded word `=?utf-8?Q?inline?=`), 3 declared `cp-1251`, 4 were UTF-7 delivery reports and 1 lacked `;` in `Content-Type`. The label names one charset, so mapping it is not charset guessing |
| 2026-10-31 | Report sync stages: `mail-sync` prints a line per stage, and `syncStatus` and `sync-status.json` gain `phase` | Before the first folder line a run could stay silent for minutes (a full local check after an incomplete run, then collecting changes from every folder); the user could not tell what was happening |
| 2026-11-01 | Д34: an IMAP folder that leaves the server during a run (deleted or renamed by the user) no longer stops the run: it is skipped with its old cursor, reported as gone, and the next run removes its local messages. Included in `0.1.0` | A first Mail.ru download of several hours failed with a protocol error after the user deleted folders meanwhile; the message did not name the cause or say that a rerun is safe. Angus keeps the session usable after the failed EXAMINE, so no second sign-in is needed. EWS downloads by item id already continue; an EWS folder lost while changes are collected still stops the run |
| 2026-11-01 | Д32: besides system flags and `$`-prefixed keywords, non-Gmail IMAP keywords `Junk`, `NonJunk` and `NotJunk` (any case) are not labels; tags stored as `$label1`…`$label5` are not labels either; no setting | Some clients set these junk-filter keywords without `$` (for example Thunderbird, to verify), which would otherwise put `NonJunk` on most messages |
| 2026-11-01 | Accept Д33 (IT-30) through offline verification and the completed Mail.ru capability check; positive EMAILID reuse on a real OBJECTID server remains optional and does not block publication | Mail.ru did not advertise OBJECTID in the checked session, so no EMAILID move test was required; capability detection, parsing, propagation and generic stableId reuse have offline coverage |
| 2026-11-01 | Drop `docs/backlog.md`: improvements after `0.1.0` and new ideas are tracked as GitHub issues; its open items were dropped, not migrated | Issues are registered on GitHub; a second list in the repository would duplicate them |
| 2026-11-01 | `0.1.0` is published as a jar on GitHub Releases, without Docker or the official MCP Registry; this repository's own GitHub URLs and the account name in `NOTICE` and `glama.json` are allowed in tracked files | The Registry needs a package such as a Docker image or an MCPB bundle; Docker suits this server poorly (no Windows Credential Manager, pandoc in the image, mounted mail data), and whether MCPB suits a Java jar is to verify; the repository's address already shows the account name |
| 2026-11-01 | Д35: version `0.1.1` adds a Docker image on GHCR and a listing in the official MCP Registry; the jar stays the recommended way to run on Windows | The Registry listing helps people find the server, and a test image built easily; Docker's limits on password sources are documented in `docs/clients.md` |
| 2026-11-01 | Accept Д37 (`summarizeSenders`, dates per folder, `from` on `search` and `summarizeSenders`) through offline verification and real-mail checks before and after a Mail.ru sync. Whether Mail.ru delivery rules route future mail is checked during normal use and does not block acceptance | The tool's capabilities were verified; delivery rules belong to the mail provider, not to this tool |
| 2026-11-12 | Д38: a sync survives transient local storage failures. Metadata and status JSON writes and the download or conversion of one message are retried briefly; a failed `sync-status.json` write is logged and does not stop the run; the local log keeps the full stack trace. No non-atomic fallback, no per-message `failed` marking and no heartbeat yet | A long `work` sync aborted three times with `UncheckedIOException` after downloading thousands of messages, Windows refuses to replace a file that a scanner or reader holds, and the log named only the exception class |
| 2026-11-12 | `syncStatus` treats a `running` status as `interrupted` when its process is gone, is the reading process without a run, or holds no index write lock; the check takes and releases the lock at once | Clients such as OpenChamber run one server per project over one data directory, so a sync thread that died left `running` in every other server forever; a sync starting during the check gets `lockedByOtherProcess` once, which is accepted |
| 2026-11-14 | Publish `0.1.1` without a real sync through the Docker image; that check stays optional in `docs/plan.md` section 2. The release includes Д36 and Д38, whose real-mail checks are still pending | The jar works on all three user mailboxes; a locally built image passed an offline check |
| 2026-11-14 | Д39: the server can also be started through JBang: `jbang-catalog.json` holds an alias to the released jar and the release workflow keeps it current. The jar remains the base artifact; nothing is published to Maven | Lowers the installation barrier (no manual download, JDK fetched by JBang) and keeps every password source, unlike Docker; the same was added to jdbc-mcp-server and redmine-mcp-server |
| 2026-12-31 | Д40: default to MCP `2026-07-28` over stdio | The team can update its MCP clients to use the new protocol |
| 2026-12-31 | Д41: optional Streamable HTTP based on jdbc-mcp-server, stdio by default, one transport per process, MODERN for both. Warn and continue when binding outside loopback without a token | Several clients can share one server and keep a sync running across client restarts. Token policy matches jdbc-mcp-server |
| 2027-01-01 | Д42 (planned, points 1–5). Keep the existing per-message sync order, originals and unchanged `meta.json`. Convert and split in memory. No generated Markdown files, `chunks.jsonl`, `contentVersion` or archive migration. Rebuild from originals | Separating download, preparation and indexing complicated recovery without evidence of mailbox timeouts. Rebuilding may take longer |
| 2027-01-01 | Д42 (6–9). Keep independent MESSAGE and CHUNK documents in one Lucene index per connection. Store text on CHUNK and use it for BM25 and optional vectors. Duplicate sender, date and folder on chunks instead of using JoinUtil | Both search modes can filter directly and locate a passage. Terms in different chunks no longer combine |
| 2027-01-01 | Д42 (10). Add subject to BM25 for all chunks and to body embeddings only. Include attachment name and heading path where applicable. Keep context separate from stored text | Context can explain a short passage. Forwarding a document under a different subject should not change its embedding |
| 2027-01-01 | Д42 (11–13). Read text from Lucene. Replace character ranges with chunk numbers for `getMessage` and `getAttachment`. Keep paths to originals. Apply optional output redaction per chunk | A hit opens directly. A secret spanning chunks can escape detection |
| 2027-01-01 | Д42 (14–16). Try USER2-small first and permit model research during implementation for ordinary office CPUs. Adapt only necessary splitting algorithms from `C:\git\lucene-rag-server` at `644ddad`. Keep short sources whole. Defer embedding reuse until measured | Analysts and developers may have no usable GPU. Keep the first implementation small |
| 2027-01-01 | Д42 (17–19). Fuse grouped ranks with RRF. Start with one filtered top-500 vector query. Automatically fetch missing model files on the first enabled indexing run. No separate download command | Bounded retrieval and simple setup. Reads stay local |
| 2027-01-01 | Д42 (20). On an isolated embedding failure publish searchable BM25 chunks and set `vectorPending` on MESSAGE. Retry from Lucene on the next sync. Stop indexing once if the model cannot load | Preserve search and reading without reconversion, a separate queue or a full rebuild for a single bad input |

## 3. Agent proposals and implementation choices

These proposals are implemented, but the record does not establish a separate user decision
for them. They do not add user decisions or change the boundaries in section 1. Current behavior
is specified in the linked engineering documents.

| Proposed on | Proposal | Reason | Implementation owner |
|---|---|---|---|
| 2026-10-25 | Use one sandboxed pandoc process per conversion | `pandoc server` listens on `0.0.0.0` | [mime-agent.md](mime-agent.md#pandoc-and-processing) |
| 2026-10-25 | Recover an invalid EWS SyncState by rescanning without invalidating known references | ItemId values remain valid | [ews-source-agent.md](ews-source-agent.md#mail-source) |
| 2026-10-25 | Refuse MCP sync after a rejected sign-in until a successful terminal mail-sync | Prevent repeated agent calls from submitting rejected credentials | [tools-agent.md](tools-agent.md#status-file-and-writer-ownership) |
