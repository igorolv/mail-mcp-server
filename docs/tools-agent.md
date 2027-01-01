# docs/tools-agent.md — MCP tools and background synchronization

Ten tools; the user-facing description of search, sender counts, dates, copies and conversations is
`docs/search.md`. Tools are Spring services returning `api/` records, never `model/`
records.
`MAIL_MCP_REDACT_SECRETS=true` optionally filters response text; see `docs/redaction-agent.md`.
Downloads, files, index, lookup IDs, stored filenames and original local paths stay unchanged.
Only JSON-RPC is written to stdout. Failures are logged through `ToolLogger.failed`
and rethrown; `IllegalArgumentException` becomes an MCP tool error with its message.

Tool and parameter descriptions are read by the calling model, so they hold only what it needs
to choose and call a tool: what the tool returns, where each argument comes from, its format,
default and cap, query syntax, and results that would otherwise be misread (partial data during
sync, grouped copies, missing attachment text). Keep converters, size-limit rationale,
`mail-reprocess`/`mail-reindex`, secret filtering, tie-break order and wording that repeats the
output schema in this document instead.

Descriptions map returned local message keys and attachment `file` identifiers to the next
tool call with the same connection. Listing offsets count cards. Body and attachment reads
continue independently with `nextChunk`. Date parameter descriptions
are consistent between `search` and `listMessages`. User-facing reading and coverage details are
in `docs/search.md`; background sync outcomes and cross-process locking are in `docs/clients.md`.

The `search`, `listMessages` and `getMessage` descriptions give the order for reviewing many
messages: list cards, choose from them, search text for what cards cannot show, then open only the
chosen messages. `search` also warns that a routine subject
does not prove automated mail is unimportant and asks the agent to report what it did not open.
This is guidance only; no tool enforces it.

## Tools

| Tool | Arguments | Result and errors |
|---|---|---|
| `listConnections` | None | Configured mailboxes in configuration order, capabilities and configuration errors; no credentials or source access. |
| `sync` | Required `connection` | Immediate `started`, `alreadyRunning`, `lockedByOtherProcess` or `refused`, with explanation. Unknown/missing connection or unusable definition raises `IllegalArgumentException`. Missing pandoc raises `IllegalStateException`. |
| `syncStatus` | Required `connection` | Current/last local run, `phase` reached, optional `progress` (`completed`/`total`/`unit`), per-folder progress, summed downloaded/failed/removed counts, timestamps, error and `signInRejected`. No file means `never`, without a phase. |
| `listFolders` | Required `connection` | Stored folder keys and paths, committed catalog counts and `synced` (cursor exists), in stored order. No index means zero counts. |
| `listMessages` | Required `connection`, `folder`; optional `offset`, `limit`, `since`, `until` | Folder cards sorted by descending date (undated last), then key; total, offset, optional nextOffset. Offset defaults to 0; limit to 50, capped at 200. Unknown folder is an error. |
| `getMessage` | Required `connection`, `key`, optional `chunk` | Indexed headers, body passage, attachment descriptors with counts and available paths. Invalid or unknown key is an error. |
| `getThread` | Required `connection`, `key`; optional `offset`, `limit` | Local conversation cards across folders, ascending date (undated last), then key; exact total, offset and optional nextOffset. Offset defaults to 0; limit to 50, capped at 200. Invalid UUID or unknown connection is an error before opening the index. Missing index/anchor is an error. |
| `getAttachment` | Required `connection`, `key`, `file`, optional `chunk` | Original path when available and indexed attachment passage. Unknown exact filename is an error. |
| `search` | Required `connection`; optional `query`, `field`, `folder`, `offset`, `limit`, `since`, `until`, `from`, `mode` | Local cards with score and body or saved attachment snippet, sorted by score descending then key. Effective `mode` (`lexical` or `hybrid`) and `totalIsExact`; exact total for lexical, bounded group total for hybrid. Offset and optional nextOffset. Query is at most 1,000 characters and may be omitted or blank only with a date bound or `from`. `from` must be one complete address. `mode` is `lexical` or `hybrid`; omitted chooses hybrid for a nonblank query on `any`/`body`/`attachmentText` when vectors are enabled, otherwise lexical. Offset defaults to 0; limit to 20, capped at 100. Unknown field/folder/mode or invalid explicit hybrid is an error. No index means zero hits. |
| `summarizeSenders` | Required `connection`; optional `groupBy`, `query`, `field`, `folder`, `since`, `until`, `offset`, `limit`, `from` | Totals for the complete match set (messages, withoutSender, undated, earliest, latest) and a page of sender rows sorted by messages descending, then sender. `groupBy` is `address` (default) or `domain`. Exact total of rows, offset and optional nextOffset. Query is at most 1,000 characters and may be omitted without a date bound. Offset defaults to 0; limit to 50, capped at 200. Unknown groupBy, field or folder, or a `from` that is not one complete address, is an error. No index means zero counts. |

`ConnectionInfo.localDataAvailable` is `Files.isDirectory(connectionDir)`, not evidence of
indexed messages or a completed sync. `FolderInfo.synced` is the presence of a cursor, not a
freshness check. `SyncService.start` maps any Lucene writer lock conflict to
`lockedByOtherProcess`, including a lock held by an offline command. That status starts no new
run and cannot imply that `syncStatus` describes the lock holder. `SyncRunner` records
`completed` after the folder pass even when individual messages increment the `failed` counter.
These distinctions are reflected in tool descriptions and response schemas.

`since` and `until` select the MIME header date, as strict `YYYY-MM-DD` at UTC midnight or
ISO-8601 datetime with explicit offset and no sub-millisecond precision. Bounds are normalized
to UTC instants in responses. `since` is inclusive and `until` exclusive: October 26–27 UTC
uses `since=2026-10-26`, `until=2026-10-28`. Either may be omitted; together they must be
ordered. Undated messages match only without bounds. Date-only search uses all folders unless
one is specified, sorts by descending date then key, returns score 0 and no snippet or attachment
attribution. Text queries retain scoring and snippets. Folder and
field are validated in both modes, and a stop-word-only query remains a text query with zero hits.
Readers reject old schemas until the index is rebuilt.

Offsets must be nonnegative and sizes positive; invalid values raise `IllegalArgumentException`.
List offsets beyond the end yield an empty page. The two text reads open one committed index
snapshot. `entry` reads the MESSAGE catalog. `passage` looks up exactly one CHUNK by owner,
source, file and ordinal. Zero chunks allow only ordinal zero and return no text. Invalid
ordinals are rejected. The result carries `body` or `text`, `chunk`, `totalChunks`, optional
`breadcrumb` and nullable `nextChunk`. See [search](search.md#results-and-snippets).

`AttachmentRef` preserves expanded MIME order, `parent`, inline status and exact `file`.
Original paths are checked for availability. Reading requires no MIME parsing or conversion.
For conversion limits see [MIME](mime-agent.md#attachment-text). Output filtering runs per
chunk and separately on display fields. A split secret can escape detection.

Every message response includes an absolute `localPath` to its directory. An agent with local
file access may read those files directly. All reading tools use local data only, without
creating a source, acquiring the writer lock, checking pandoc or accessing the network.
Coverage can be incomplete during synchronization: check `listFolders.synced` for the first
completed folder pass and `syncStatus` for current progress. A committed catalog can lag files
being processed. `MailIndexReader` opens the latest commit once per call.

All tools advertise read-only and non-destructive hints. `sync` is not idempotent.
MCP resources and mail writing are not implemented here.

## Message flags

`MessageSummary`, `SearchHitInfo`, `GetMessageResult` and `ThreadMessageInfo` append optional
Boolean `read` and `flagged`. True and false are JSON booleans; unknown is omitted.
They describe the latest successful remote observation, not live state. `flagged` means the
user flag/star, not sender importance or Gmail Important. Booleans bypass SecretRedactor.

Message reads, lists, search and thread cards read flags from the committed MESSAGE. Existing date bounds, conversation links,
sorting and pagination are unchanged. Opening the writer rebuilds old schemas offline, or the
user runs `mail-reindex <connection>`; old metadata remains unknown until a requested sync.
Every sync refreshes flags on known mail from the folder changes (IMAP FLAGS in the UID listing,
EWS ReadFlagChange/Update), without MIME downloads, conversion or a pass over all messages. Missing fields preserve known values independently; false clears them.
Original files, state/error, SHA-256 and download time remain unchanged. Flags do not participate
in move matching; destination observations apply after reuse. Flag-only updates and moves count
as zero downloaded, failed and removed, preserving rescan reports and the background summary.
EWS and Mail.ru read/flag observations have user-run results in `docs/results.md`, sections 1–2.
Remaining cross-tool and flag-clearing checks are in `docs/plan.md` section 2.

## Message labels

The same four records append optional `List<String> labels` after `flagged`: mailbox labels of
the latest observation, omitted when unknown or when the provider has none, empty when known
empty. Gmail labels and non-Gmail IMAP keywords (`docs/imap-source-agent.md`), plus Outlook
categories (`docs/ews-source-agent.md`), fill this provider-neutral field without changing the response or
`label` search contract. Labels are text and pass through `SecretRedactor.texts`, like folder paths.
All four read labels from the committed MESSAGE.
The `field` description of `search` lists `label`; it is part of `any`. The provider `stableId`
is used only for synchronization and is never returned.

## Threads

`ThreadTools.getThread` returns `GetThreadResult(connection, key, total, offset, nextOffset,
messages)`. `ThreadMessageInfo` includes key, local folder key, date, displayed from, subject,
hasAttachments, state and absolute message directory localPath. No bodies or raw header IDs
are exposed. Subject/from use `SecretRedactor`; keys, folder keys, paths and dates stay original.
Optional `copies` contains the other local copies as `{key, folder}` and is omitted when empty;
copy keys and folder keys bypass `SecretRedactor`.

One committed `MailIndexReader` snapshot supplies the anchor and live documents from one
connection. Each local key is a node, separate from header-ID nodes, linked to its own
Message-ID and every usable In-Reply-To/References ID. Matching is case-sensitive. Surrounding
whitespace is trimmed; IDs must be angle-bracketed, nonempty, without whitespace or nested
brackets. Message-ID must be exactly one such ID with no other text; reply headers contribute
all valid IDs, deduplicated. Missing/malformed IDs contribute no links. A known card without
usable headers is a singleton, including failed messages.

An undirected traversal with visited sets finds ancestors, descendants and missing-parent
siblings and terminates on cycles. No subject, participant, date or provider-ID creates links.
The complete component sorts by ascending date, undated last, then key and groups copies
using the identity rule in Search below. The first member (smallest key for equal-date copies)
represents the group; other members appear in the same order under `copies`. Grouping happens
before paging. total and offsets count groups, exactly for the snapshot; offsets beyond the end
return no cards and no nextOffset. Separate calls can see different commits, as with listMessages; no snapshot token
or cache is retained.

Only key, ref, date, from, subject and the three stored header fields are scanned; full stored card
fields are fetched for the returned page. No bodies, MIME, attachment text, source construction
or pandoc are involved; reading works while the writer lock is held. Conversations use the current
catalog without persisted thread data. Missing index/anchor raises
`IllegalArgumentException("Message is not indexed; use listMessages")`. Old schemas raise the
same rebuild error as search below.

## Search

Text queries and highlighting share the index analyzer. Incompatible indexes require
an offline rebuild or a requested sync. Reader calls never trigger a rebuild.

`SearchTools.search` returns `SearchResult(connection, query, field, folder, total, offset,
nextOffset, hits, since, until, from, mode, totalIsExact)`. Each `SearchHitInfo` includes key, folder key, date, displayed from, subject,
hasAttachments, state, score, snippet and the absolute message directory `localPath`.
Optional `copies` lists other matching local copies as `{key, folder}`; empty lists are omitted.
Copies need the same stored Message-ID after `strip()`, exactly one nonempty bracketed ID
without whitespace or nested brackets, compared case-sensitively; equal known stored dates;
and equal nonblank stored from and subject strings, compared verbatim. Missing/invalid parts
leave each document separate, including failed entries without headers. Bodies, sizes, folders
and flags do not participate; grouping never crosses connections.

The reader groups the complete matching set after query, folder and date filters, before paging.
The first member in score-descending/key order (date-descending/key for date-only queries)
represents the group with its card, score and snippet. Other members keep that order in `copies`;
only documents matching the query and filters themselves participate. Exact total, offset,
limit and nextOffset count groups. Small stored identity fields are read for all matches;
full cards and snippets only for the returned page. Grouping uses existing stored identity fields
without an additional schema change. Stored messages, listMessages and listFolders counts remain unchanged.

Search and sender summaries share the same owner winners and copy groups. BM25 scores
are compared within each owner before grouping. Only returned passage hits are rendered.
`snippetChunk` identifies the source ordinal and `breadcrumb` gives optional heading context.
`snippetAttachmentFile` is the exact lookup identifier and `snippetAttachmentName` is the
filtered display name. Metadata-only hits omit passage fields. The highlighter marks matches
with `**` after optional filtering of that complete chunk. See [storage](storage-agent.md#sync-status-and-tool-readers).

Search modes are described for users in [search](search.md#search-modes). Explicit `lexical`
keeps standard Lucene query syntax, exact totals, filter-only and date-only behavior, and `totalIsExact=true`.
Explicit `hybrid` requires an enabled local model, a nonblank query and field `any`, `body` or
`attachmentText`; other fields and unknown modes such as `vector` are rejected. With no mode the
reader attempts hybrid only for those fields and a nonblank query when vectors are enabled.
Model missing, corrupt, version-incompatible with the commit key, or unable to initialize falls
back to the full lexical search for an omitted mode (`mode=lexical`, `totalIsExact=true`, identical
hits and exact paging, including beyond 100 groups); explicit hybrid returns an actionable error.
Reads never download or repair model files.

Hybrid uses one committed reader snapshot. Its vector branch runs one `KnnFloatVectorQuery` with
configured k and direct filters on eligible CHUNK documents for source (`body`/`attachmentText` per field),
folder, sender and date; there is no retry to fill pages. Each branch takes the best hit per owner,
groups copies by stored identity and applies the configured branch limit. Fusion uses reciprocal rank fusion
by group identity (`1 / (rrfK + rank)` summed over present branches, one-based ranks), prefers the
winning passage with the larger contribution (lexical on ties), uses the only passage when one
branch has none, and keeps owner, attachment and ordinal together. The [configured final limit](clients.md#processing-settings)
applies before paging. `total` is its size before paging and `totalIsExact=false`. A vector-won passage renders
safe filtered context without invented highlights; a lexical-won passage keeps highlighting.
Output filtering applies per chunk before shortening; keys, folder keys and lookup filenames stay
unchanged. Hybrid never returns vectors or formatted model inputs.

| Field group | Index fields |
|---|---|
| `any` (default) | All fields below plus `breadcrumb` and `breadcrumb_en`, within one document |
| `subject` | `subject`, `subject_en` |
| `body` | `body`, `body_en` |
| `from` | `fromAddress`, `fromName` |
| `to` | `toAddress`, `toName`, `ccAddress`, `ccName` |
| `attachmentName` | `attachmentName`, `attachmentFile` |
| `attachmentText` | `attachmentText`, `attachmentText_en` |

A query consisting of one full address excludes `fromName`, `toName` and `ccName`; all other
fields in the chosen group still apply, including body text for `any`.

Query words are combined with MUST after analysis; quoted text is a phrase. Text analyzers
remove common stop words, so stop-word-only queries may return nothing. Address and filename
analysis differ as described in `docs/storage-agent.md`.
`SimpleQueryParser` enables phrase and whitespace operators; fuzzy/wildcard syntax is disabled.
Russian and English word forms match; full addresses must be complete. Filenames match whole
or by component. Search has no source or pandoc access; `listFolders.synced` shows coverage.
The tool description warns the caller that irregular forms and synonyms may be missed and tells
it to retry with other forms, synonyms or the other language before concluding mail is absent.
The tool description separates search modes, retry guidance and reading results into paragraphs.
Parameter descriptions own query syntax, field selection, folder keys, pagination and dates.
They explicitly rule out query prefixes such as `from:`, illustrate an exact address lookup,
distinguish it from `any` content matches, and identify dates as MIME-header dates. The result
guidance maps the connection, hit key and `snippetAttachmentFile` to `getMessage`/`getAttachment`,
uses `snippetChunk` to open a passage and explains that matching copies
are grouped before counting and paging.
An old schema raises `IllegalStateException` consistently across all index-reading tools
(`listFolders`, `listMessages`, `getMessage`, `getAttachment`, `getThread`, `search`,
`summarizeSenders`) with the actual connection name:
`The index was built by an older version; run 'mail-reindex <connection>' in a terminal or start a sync to rebuild it`.
Use offline `mail-reindex` or a requested sync to rebuild from disk.

The 2026-10-26 offline control set processes all 48 synthetic MIME messages and scores
all 80 queries: recall **79/86 = 0.918605**, **7 false positives**. Q061 now finds S001 through
`attachmentText` (the CSV attachment). Before attachment text the baseline was 78/86 = 0.906977.
The fixtures' redaction-before-index proposal is superseded: raw synthetic text is indexed,
and optional response filtering does not remove search matches.

| Category | Expected matches found / expected | False positives |
|---|---|---|
| ru-noun-forms | 16/16 | 0 |
| ru-irregular | 0/7 | 0 |
| ru-verb-adj | 5/5 | 0 |
| ru-yo | 3/3 | 0 |
| ru-names | 5/5 | 3 |
| en-forms | 17/17 | 0 |
| mixed-lang | 5/5 | 0 |
| address | 4/4 | 0 |
| filename | 8/8 | 0 |
| identifier | 5/5 | 0 |
| precision | 6/6 | 2 |
| stopwords-phrase | 3/3 | 0 |
| case | 2/2 | 0 |
| redacted | 0/0 | 2 |

Misses: Q011:S010, Q012:S009, Q012:S011, Q013:S010, Q014:S013, Q015:S015, Q016:S017.
Wrong matches: Q025:S024, Q028:S025, Q029:S024, Q067:S037, Q068:S041,
Q079:S047, Q080:S048. Snowball misses irregular Russian forms and conflates some names;
precision collisions and raw synthetic secret matches remain accepted limitations.
`SearchControlSetTest` requires recall ≥ 0.91 and at most 7 false positives.

## Sender summary

`SearchTools.summarizeSenders` returns `SummarizeSendersResult`; each `SenderInfo` holds the sender,
messages, earliest, latest and `folders` as `{folder, count, earliest, latest}`, sorted by count
descending, then key.
`MailIndexReader.senders` applies the query, folder, date and `from` filters of search, then groups copies
by the identity rule in Search above, reading coordinates and stored identity fields; it reads no bodies,
MIME or attachment text. Messages count groups; folder counts count every member,
so their sum can exceed messages. Copies share a stored `from` by that rule, so a group has one sender.

The address is parsed from the stored display `from`: `Name <address>` or a bare address, lowercased.
Several senders, a value without `@` and a missing `from` (failed messages) count as `withoutSender`
and appear in no row. The domain is the text after the last `@`. Query and schema checks match those of search. Sender and query echo pass
through `SecretRedactor`; grouping and counts use raw values.

`from` in `search` and `summarizeSenders` filters on the lowercased `fromAddress` (MESSAGE)
or `chunkSender` (CHUNK) before scoring. It restricts results to messages with that
address among their senders; its value is echoed, redacted. With `search` and no query, `from` lists
cards as date-only search does.

The `summarizeSenders` description states that counts do
not show mailbox rules or when messages were moved. This is guidance only. `summarizeSenders`
always uses lexical matching and exact totals; it does not load or query the embedding model.

## Status file and writer ownership

Sync discovery, observation updates, matching and recovery are specified in
[storage-agent.md](storage-agent.md#disk-layout) and its "Write order and failures" and
"Lucene catalog and reconciliation" sections. The runner can reuse removed saved messages by a
provider `stableId` (Gmail `X-GM-MSGID` or non-Gmail RFC 8474 `EMAILID` when `OBJECTID` is advertised),
including across UIDVALIDITY resets, only under the storage uniqueness rule. It uses the metadata
heuristic when no saved `stableId` exists. The identifier remains internal and is never returned
by tools. Reuse preserves the local key and content, and increases
none of the downloaded/failed/removed counters. No reading tool initiates source requests.

`sync-status.json` is atomically replaced by `SyncRunner`, which runs only while its caller holds
the connection's Lucene writer lock. Fields: `state` (running/completed/failed), `pid`,
`startedAt`, optional `finishedAt`, ordered `folders`, optional `error`, `signInRejected`,
`phase`: the `SyncPhase` id reached (`preparingModel` when vectors are enabled, `checkingLocal`,
`signingIn`, `checkingFolders`, `applyingChanges`, `downloading`; stages and their output in
[commands.md](commands.md#mail-sync)), and optional `progress` (`completed`, `total`, `unit`:
`bytes` while downloading built-in model files in `preparingModel`, `messages` while checking or
reindexing saved messages in `checkingLocal` and while downloading messages in `downloading`,
`folders` in `checkingFolders`; cleared on completion, retained on failure, null in older status
files). Progress writes inside a phase are throttled to at most once every two seconds between
commits and boundaries. A failed run keeps the phase where it stopped; status
files written before phases read as null. `SyncRunner` writes the status and logs
`Sync phase: <id>` at INFO before it tells its `SyncListener`; `mail-sync` prints listener events,
the background run only collects folder progress.
Each folder entry contains `path`, cumulative `downloaded`, `failed`, `removed`, `reset`, `done`, `rescanned`, `gone`. `reset` means IMAP UIDVALIDITY invalidated remote refs;
`rescanned` means EWS recovered an invalid SyncState by a full traversal without invalidating
known refs; `gone` (with `done`) means the source reported the folder gone during the run
(`FolderGoneException`, see [storage-agent.md](storage-agent.md), "Write order and failures").
Old status JSON without `rescanned` or `gone` reads them as false.
Progress replaces an entry without changing its first-appearance order. Status is written before
reconciliation, on each phase change, after each progress report, and on completion/failure. Run errors use fixed
`SyncErrors` descriptions. The status file is diagnostic: a failed write is retried with the other
metadata writes and then logged with its stack trace, and the run continues; a run whose final
write fails leaves the previous status in place.

Readers in any process can inspect the file. If it says running, this process is not running that
connection, and its pid is no longer alive, or is this process (whose final write failed), or is
another live process that does not hold the index write lock, `syncStatus` reports `interrupted`
without rewriting the file. Every run holds that lock until after its final status write; several
client projects can each run their own server over one data directory, so a live pid alone does
not prove a run. The check takes the lock and releases it at once (`MailIndex.writerActive`); a
sync starting in that instant gets `lockedByOtherProcess` once. There is no timeout or heartbeat.

An IMAP authentication failure or EWS authentication exception sets `signInRejected=true`.
Every MCP process then refuses further starts before looking for pandoc or opening a source.
The user fixes the local connection configuration and runs `mail-sync <connection>` in a terminal;
a successful run clears the flag. Restart the MCP server as well if its startup configuration
has changed. Tools do not automatically retry a rejected sign-in.
A rejected sign-in also drops a `windowsCredential` or `passwordCommand` value kept in this
process. A password that could not be obtained is not a rejection: no credentials were sent, `signInRejected` stays false, the fixed
message goes to `error`, and the next `sync` may start (`docs/build-config-agent.md`,
"Windows Credential Manager" and "Password commands").

`SyncService.start` checks the definition, in-process running map, rejected status, pandoc and
model configuration (`vectorVersion`), then opens the Lucene writer before constructing a lazy
source. It does not download or load the embedding model synchronously: the background worker
prepares the model during `preparingModel` before local reconciliation and before signing in, so
model load failures record `state=failed`, `phase=preparingModel`, the model error message and
`signInRejected=false` without contacting the mailbox. A competing writer returns
`lockedByOtherProcess` without opening a source or changing status. One daemon platform thread
named `sync-<connection>` owns the source and index for its run; it closes both, logs a local or
unexpected failure with its full stack trace (EWS, IMAP, OAuth, password and lock failures by
exception class only, `SyncErrors.needsStackTrace`) and removes itself from the running map. After resources close, one INFO
summary reports state, durationMs, downloaded, failed and removed:
`Background sync finished: state={}, durationMs={}, downloaded={}, failed={}, removed={}`. Downloaded counts converted
new messages; failed counts per-message failures; removed counts removed local messages. Reused
apparent moves count as none of these, so zero downloads may include recognized moves. Totals
use the latest cumulative report for each folder, so on failure an unreported partial batch may
be missing. Run-level errors do not increase failed. No summary is emitted for a start that does
not reach the worker. A close failure makes the summary failed even if the runner already saved
completed status. The summary contains no mail data or connection identifiers. When the last
run of the process ends, the thread calls `System.gc()`: parsing inflates the heap, and G1 keeps
it committed while the server idles (one process held about 1.4 GB after a sync), so a full
collection returns it to the OS without JVM flags in client configurations. There is no
scheduler or queue.
The `SyncTools` Spring service uses bean name `mailSyncTools` because Spring AI defines its own
`syncTools` bean. `SyncConfig` supplies `SyncService` with `Pandoc::locate`.
