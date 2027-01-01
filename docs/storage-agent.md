# docs/storage-agent.md — message directories and the derived catalog

Message directories, the derived Lucene index (schema 6), synchronization, MIME/body
processing, search and attachment text. Principles and data flow: `docs/plan.md` 3.1–3.2.
`MessageStore` and `MailIndex` take one connection directory; neither contacts a mailbox.

<a id="planned-chunk-index"></a>
## Chunk index

The lexical and reading part of [Д42](decisions.md#2-current-decisions) uses BM25; optional local
embeddings add one vector per chunk and hybrid search.

Keep the existing sync session, writer, batch commits and cursor order. For each download,
save the original and sync metadata, decode attachments, convert text in memory, split
each source independently and index the result before continuing. The message directory
retains `message.eml`, the existing `meta.json` and original files in `attachments/`.
Reindexing repeats local conversion from originals. Generated Markdown and JSONL files
are unnecessary. A user-supplied Markdown attachment remains an original.

One connection has one Lucene index. For a short body and a DOCX split into 15 pieces,
the index contains one MESSAGE and 16 CHUNK documents.

| Document | Data and use |
|---|---|
| MESSAGE | Catalog key, sync observations, headers, thread links, descriptors and source counts. Metadata queries include messages without text. |
| CHUNK | Owner key, body or attachment, exact stored filename if applicable, source-local ordinal, heading path, stored text and searchable context, and optional cosine `KnnFloatVectorField` vector. Sender address, date and numeric folder key support direct filters. |

Use the local key for ownership. A move changes the MESSAGE and the chunks' numeric
folder DocValues together before commit. No conversion is needed.
Flags and labels change only MESSAGE. A full replacement or deletion covers both types.

Search ranks chunks, collapses them by message and groups matching copies before
paging. A hit can identify a stored chunk for the reading tools. Original paths remain
available. Filter output independently for each chunk before rendering a snippet.

### Vectors and model versions

With vectors enabled, chunks of one message are embedded before `put` in per-message batches
chosen by the model's CPU/CUDA batch size for the session's actual device; vectors are added to the
same CHUNK documents before atomic publication and publication order is unchanged. A direct folder
move or metadata update preserves existing vectors; deleting a message removes all its chunks and
vectors. Full `mail-reindex` rebuilds vectors from saved originals through the same per-message
indexing code and `SyncRunner.restore`, committing at the configured interval and at the end. There is no
vector cache, reuse between messages, lookup by text hash or second index.

The `chunkMaxChars` commit key stores any splitting limit other than 16,000 (the legacy schema-6
implicit size). Its absence means 16,000 UTF-16 code units; the current default is 4,096. A
different size requires explicit reindexing even for lexical indexes.
Commit frequency and file size thresholds do not affect index compatibility.

The selected model's `vectorVersion` is stored as the `vectorVersion` commit key alongside
`schema=6`; lexical indexes omit the key. Opening a writer compares the stored version with the
expected configuration in either direction; a mismatch requires an explicit
`mail-reindex <connection>` and is never rebuilt automatically. Sync and `mail-reprocess` refuse
such an index before modifying it or signing in, while lexical reads remain available on a
compatible schema. A model download, verification or initialization failure stops indexing with
one error. If embedding one message fails, its complete chunk set is published without vectors,
keeping the converted state and BM25/hybrid lexical searchability; no retry state is stored and
unchanged syncs leave the message alone. Embedded and truncated chunk counts are logged per
indexing run and never stored in Lucene. See [search.md](search.md#search-modes) for search
behavior and [clients.md](clients.md#environment-variables) for model settings.

## Disk layout

Under `ConnectionDefinition.connectionDir()`:

```text
<connection>/
  folders.json
  sync-status.json
  messages/<k2>/<key>/
    message.eml
    meta.json
    attachments/<n>__<sanitized name>
  index/
```

`key` is a lowercase canonical UUID; `k2` is its first two characters. `messageDir` validates
the key without I/O. `createMessageDir` requires a new directory. `keys` returns sorted valid
message directory names under the matching prefix; unrelated names and files are ignored.
`delete` removes a message directory recursively and leaves its prefix directory.

`meta.json` example (synthetic):

```json
{
  "key": "3f2a0000-0000-0000-0000-000000000001",
  "folderKey": "f1",
  "folder": "INBOX",
  "ref": "101",
  "size": 12,
  "sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
  "downloadedAt": "2026-10-25T12:00:00Z",
  "state": "downloaded"
}
```

States are `downloaded`, `converted` and `failed`. A failed download has size 0, no SHA-256 and
an `error` explaining the failure; it may have no `message.eml`. Null properties are omitted
by the configured Jackson 3 mapper and read back as null. Converted messages retain decoded
files under `attachments/`. Body and attachment text live only in the derived index. Old generated
text files are ignored. Conversion failures retain original MIME, size and SHA-256 with
`state=failed` and a fixed error. Missing attachment text does not change message state.
See `docs/mime-agent.md` for parsing, naming and pandoc rules.

Two provider-neutral fields come from the source when it has them. `stableId` is the provider's
own message identifier that survives moves and UID changes: Gmail `X-GM-MSGID`, kept as a decimal
string, or non-Gmail RFC 8474 `EMAILID`, kept with its exact case when `OBJECTID` is advertised
(`docs/imap-source-agent.md`). `labels` are the mailbox labels of the latest observation: Gmail labels or
non-Gmail IMAP keywords, mapped by the IMAP source (`docs/imap-source-agent.md`), or Outlook
categories, preserved as returned by EWS (`docs/ews-source-agent.md`). Both fields are absent in
old `meta.json` files; when a provider does not supply a field it reads as null, which means unknown.
An empty label list means the message has no labels. Processing, failures, offline reprocessing, reindexing and
flag updates preserve them; a sync observation replaces either one only when the source returned it.
The XLSX exception uses the resolved format and actual file size, including inside containers;
binary XLS uses the general file size limit. Conversion is best effort: compressed XLSX size does not bound
eager POI memory usage, and smaller spreadsheets can still be expensive. The threshold reduces
risk without guaranteeing prevention of out-of-memory failures.

`MessageMeta.fingerprint` is nullable and old JSON reads it as null; the old Java constructor
also defaults it to null. `MessageFingerprint(messageId, size, sentAt, from, subject)` holds
source-reported metadata. Its nullable Long size is independent of `MessageMeta.size` (MIME
bytes); EWS item size can differ. Matching needs one nonempty angle-bracketed Message-ID without
whitespace/nested brackets, positive size, known Instant, nonblank sender and subject. Only
ID/address outer whitespace is stripped; comparison preserves case and the exact decoded subject.
Processing, reprocessing and reindexing preserve the fingerprint. Its Message-ID is indexed as
`fingerprintId` for candidate lookup; full fingerprints stay in metadata. Flags have separate
stored fields.

Files inside EML, ZIP, MSG and TNEF containers share the same flat `attachments/` directory
and numbering as MIME attachments. Their `AttachmentInfo.parent` points to the containing
attachment's stored filename. Processing and rebuilding derive the expanded list from saved
containers. Reads use the indexed descriptors. Reprocessing can re-extract missing files.
MSG/TNEF expansion can renumber later extracted files in a mixed list. Finish reprocessing a
connection before attachment lookup/search with this version; extracted filenames are not
stable across the upgrade. `mail-reindex` alone does not create child files.
Original MIME/container bytes are preserved; embedded MAPI directories gain derived standalone
`.msg` files with adapted property headers and the root named-property mapping.

`folders.json` example (synthetic):

```json
{
  "folders": [
    { "key": "f1", "remoteId": "INBOX", "path": "INBOX", "cursor": "7" }
  ]
}
```

Sync assigns local folder keys. The source owns the opaque cursor; null means no full pass yet.
A missing folders file returns an empty list. Missing metadata returns an empty `Optional`.

`SyncRunner` matches folders by `remoteId`, preserving a known folder's key and cursor while
updating its path. New keys are `f<n>`, one above the largest number in the local list before
vanished folders are dropped, starting at `f1`. A key dropped in an earlier run may be reused.
After restoration, changes and metadata for all included folders are discovered before any
removal or cursor update. Discovery failure retains candidates and old cursors. New/retained
folders in server order are saved with old/null cursors before applying changes, followed by
vanished-folder entries. Their identities remain until all changes commit. A reset removes all
local messages of that folder, even if the source's removed list is incomplete, then downloads
the added refs; both ends of a UIDVALIDITY reset are excluded from heuristic move matching,
though not from `stableId` matching (below). EWS rescans
do not invalidate refs and remain eligible.

Move matching uses the pre-run metadata before refreshing retained messages. An old converted
message with existing MIME must be explicitly removed in this run, with a complete fingerprint
equal to a new ref's fingerprint in a different folder of this connection. The fingerprint is the
saved one or, when none is saved, one built from the saved `message.eml` headers
(`MimeReader.fingerprint`; never persisted). Exactly one old occurrence and one current remote
occurrence are required across the entire connection: current means the saved fingerprints of
retained messages plus the fetched ones of added refs. A retained copy without a saved
fingerprint is not visible to this check. Ambiguity, missing evidence, failed
or downloaded entries and cross-connection entries cannot supply moves. No candidate is kept
after a completed run. Duplicate Message-IDs with different metadata remain distinct identities.

A candidate with a saved `stableId` uses that identity instead of a fingerprint, in the same pass
(`SyncRunner.matches`) and under the same uniqueness rule: exactly one stored document with that
`stableId` (the candidate, found with `keysByStableId`) and exactly one current remote occurrence
(retained documents with it plus added refs observed with it). Because the identifier survives UID
changes, this match also applies within one folder and across a UIDVALIDITY reset, including UIDs
reused for other messages. Such a candidate never matches by fingerprint; candidates without a
`stableId` (other providers, metadata saved before Д7) keep the heuristic. A message present in two
included folders at once is two stored messages, as for every provider: one directory per remote
ref; search and conversations group them as copies. RFC 8474 permits identical content to share
an EMAILID with different flags or keywords; the same uniqueness rule rejects such ambiguity
and leaves ordinary removal/download behavior in place.

Only added refs receive a metadata snapshot, in protocol batches of at most 100 without
MIME/body downloads (Д29). Known messages keep their saved fingerprints: a flag-only observation
carries none and never clears one. Reuse atomically
rewrites the folder key/path, remote ref, fingerprint and observed destination flags, labels and
`stableId`, then calls `MailIndex.updateMetadata`. UUID, physical directory, state/error,
MIME size/SHA-256/time, text and attachments stay unchanged. Equal metadata can conceal different bytes:
this heuristic does not verify remote byte identity; SHA-256 describes the saved original only.

Nullable `MessageMeta.read` and `flagged` store the latest successful observations.
Old JSON and compatibility constructors default both to null; null is omitted, while false
serializes as a boolean false. `flagged` means the user flag/star, not sender importance or
Gmail Important. Processing, failures, offline reprocessing and reindexing preserve both.

Every flag observation (from the folder changes for known refs, from metadata for added refs)
refreshes each known field independently: missing/unsupported data retains
the old value, explicit false clears it. Added messages receive observed flags even when download
fails. Retained entries rewrite metadata atomically only when it changes; changed flags rebuild
the MESSAGE from its stored catalog without download, conversion or content writes.
State, error, download time, SHA-256, body and attachments remain unchanged. Unchanged flags
cause no metadata/document rewrites. Flags are excluded from move fingerprints; reused moves
take observed destination flags. UIDVALIDITY resets use only fresh metadata.
Flag-only updates and moves add no downloaded/failed/removed count; rescan reporting is unchanged.

Old metadata restores unknown flags. An offline reindex
cannot observe remote state. Reconciliation repairs a flag, label or `stableId` mismatch after
metadata was saved before an interrupted index write, just as for folder/ref mismatches. Labels
follow the flag rules: a changed label list rewrites metadata and the document without download,
conversion or content writes, and counts as no downloaded/failed/removed message. An explicit
empty list clears saved labels; a null observation preserves them.

## Write order and failures

`SyncRunner` creates the message directory, asks `MailSource` to download `message.eml`, then
writes `meta.json` with `state=downloaded`, size, SHA-256 and download time. `MessageProcessor`
replaces extracted attachments, converts and splits in memory, then writes metadata with
`state=converted` or `failed`. The runner calls `MailIndex.put` with metadata, headers
and ordered chunks before continuing. Failures supply null headers and an empty chunk list.
`MessageStore` never writes MIME.
Without metadata, the directory is incomplete.
Metadata writes require an existing message directory; saving folders creates the connection
directory if needed. Constructors perform no I/O.

The runner applies matches and commits before unmatched removals, including vanished-folder
removals. It deletes an old key only while metadata still identifies the old folder/ref, so a
reassigned key survives removal of its original folder. Downloads commit at the configured interval
(including failed messages) and at folder end. Only after all planned changes commit does
one `folders.json` replacement save all new cursors and drop vanished folders. No cursor advances
on partial completion. With old cursors, current local refs skip already stored additions on
rerun. A `MessageUnavailableException` writes `state=failed`, size 0, null SHA-256 and the
exception's fixed message, without `message.eml`. Its ref is indexed, so the next run does not
retry it; normal removals delete failed messages too. A `FolderGoneException` (a listed folder
has left the server, for example deleted or renamed by the user during the run) skips that folder
instead: thrown while collecting changes, the folder gets no plan; thrown by a download, the
runner deletes the new empty message directory and stops that folder, keeping messages already
saved. Either way the folder keeps its old cursor in `folders.json` and reports
`FolderProgress.gone`; the next run no longer lists it and removes it as a vanished folder.
Other exceptions propagate without cleanup; the next run reconciles before contacting
the source. A local storage failure in one message — the download, or the conversion with its
metadata write — is retried twice, 250 ms and 1 s apart, before it propagates: a scanner or
another reader can hold a file briefly. The message keeps its key and directory, and a retried
step replaces its own output. `MessageUnavailableException`, `FolderGoneException` and a failure
of the index writer are not retried. Closing the index commits
pending entries, including a partial batch with completed metadata.

`FolderProgress.downloaded` counts new messages ending converted; `failed` includes download
and conversion failures. Reused moves count as neither downloaded, failed nor removed; zero
downloads can include recognized moves. Conversion failures are not automatically retried. The offline
`mail-reprocess` command processes every message with metadata and MIME, replacing output and
indexed chunks. Entries without MIME remain unchanged on disk. Failed metadata-only entries
are retained in the index without increasing processing counters.

Metadata, folders and sync status JSON files are written to a temporary file in the target
directory, then moved with `ATOMIC_MOVE` and `REPLACE_EXISTING`. Temporary files are cleaned up
after a write. A failed write is retried up to four attempts, 50 ms, 150 ms and 500 ms apart,
because Windows refuses to replace a file that a scanner or another process holds open; there is
no non-atomic fallback, which would delete the target first on Windows and can lose it. After the
last attempt the write fails as before. File I/O failures become `UncheckedIOException`; Jackson
exceptions propagate unchanged and are not retried.

## Lucene catalog and reconciliation

`MailIndexReader.open(dir)` opens a committed snapshot. Readers never rebuild an index.
`MailIndex.openWriter` creates `index/` and opens an `IndexWriter` on `FSDirectory` using
the shared `MailAnalyzers.analyzer()`.
Lucene core, analysis-common, queryparser and highlighter use 10.5.2.
The exact `owner` term spans both types. `type` selects MESSAGE or CHUNK. Only MESSAGE has
the exact `key` update term. Its stored `catalog` contains structured `MailMessage` headers,
ordered attachment descriptors and counts keyed by exact file (empty string for the body,
absent count means zero). The remaining MESSAGE fields are listed below.

| Field | Value | Type |
|---|---|---|
| `key` | Local UUID | `StringField`, stored |
| `keySort` | Local UUID for tie-breaking | `SortedDocValuesField`, not stored |
| `ref` | `folderKey + "/" + ref` | `StringField`, stored |
| `folder` | Folder path | `StringField`, stored |
| `state` | Lowercase state | `StringField`, stored |
| `read`, `flagged` | Literal `true` or `false`; omitted when unknown | `StringField`, stored |
| `stableId` | Provider message identifier, absent when null | `StringField`, stored |
| `labels` | Mailbox labels joined by newline; empty string when known empty, absent when unknown | `StoredField` only |
| `label` | One label per value, whole words lowercased without stemming or word forms | `TextField`, not stored |
| `error` | Failure explanation, only when non-null | `StoredField` |
| `date` | Epoch milliseconds, absent when null | `LongPoint`, `StoredField`, `NumericDocValuesField` |
| `subject` | Decoded subject | `TextField`, stored |
| `subject_en` | Same subject | `TextField`, not stored |
| `from`, `to`, `cc` | Display addresses joined by `, ` as `Name <address>` or `address` | `StoredField` only |
| `fromAddress`, `toAddress`, `ccAddress` | One complete address per value | `TextField`, not stored |
| `fromName`, `toName`, `ccName` | One non-null display name per value | `TextField`, not stored |
| `messageId`, `inReplyTo` | Header value, absent when null | `StringField`, stored |
| `references` | One field per reference ID | `StringField`, stored |
| `attachmentNames` | Decoded names, or stored filenames when unnamed, joined by newline | `StoredField` only |
| `attachmentName`, `attachmentFile` | One decoded name per attachment, falling back to its stored filename | `TextField`, not stored |

`MailAnalyzers` uses one shared `PerFieldAnalyzerWrapper` with the default `RussianAnalyzer`.
The `_en` fields use `EnglishAnalyzer` with both English and Russian default stop words.
Address fields and `attachmentFile` use `KeywordTokenizer` and `LowerCaseFilter`, preserving
complete addresses and filenames. `attachmentName` uses `PatternTokenizer("[^\\p{L}\\p{N}]+", -1)`,
`LowerCaseFilter` and Snowball's `RussianStemmer`, splitting underscores and punctuation.
Each CHUNK stores one `body` or `attachmentText` value with an unstored English companion.
Exact `owner`, `source`, optional `file` and `ordinal` terms locate it. Stored `position` preserves
attachment order. Subject, optional breadcrumb (also stored) and the attachment's own filename
are separate context fields. The filter-only `chunkSender` holds normalized sender terms. Date points are duplicated. The dedicated
numeric DocValues-only `chunkFolder` holds the number in the local folder key. Both types use
`keySort`. No aggregate text field is built.

Every commit carries `schema=6` (`MailIndex.SCHEMA`), plus `vectorVersion` only for an index with
vectors. Readers and writers treat an absent or different schema and the legacy `wordForms` commit
key as incompatible. This prevents mixing old custom stems with standard Lucene analysis. Writers
rebuild incompatible schema indexes in place with `OpenMode.CREATE`; a vector version mismatch on
a current schema is refused instead (`VectorVersionMismatchException`) and needs an explicit
offline rebuild. `openWriter(dir, true)` always recreates the index with the expected vector
version. No second generation is kept.
The next `SyncRunner.restore` reconciles every missing entry from disk before network access:
converted entries repeat local conversion without rewriting originals or metadata,
downloaded entries are processed,
and failed entries get metadata only. It commits at the configured interval and at the end.
`mail-reindex <connection>` runs this restoration offline with recreation forced; it checks
pandoc before taking the writer lock.

`put` atomically replaces all documents by owner via `updateDocuments`. Deletion uses the
same owner term. Metadata changes rebuild only MESSAGE from the stored catalog. A move
updates `chunkFolder` by owner before replacing MESSAGE in the same commit. An interruption
between the writes leaves a stale MESSAGE that full reconciliation can detect and repair.
Same-key path changes, flags and labels leave chunks alone.

`keys` and `folderRefs` open and close an NRT
reader of the writer, so pending changes are visible before commit. Folder lookup uses the
`folderKey + "/"` prefix: `f1` excludes `f10`, and `/` inside a server ref is preserved.

Lucene's `write.lock` allows one writer per connection. A second writer fails immediately with
`IndexLockedException` and the message `Connection is being synchronized by another process`.
There is no retry or additional lock. Closing commits the writer and closes the directory.
Other Lucene I/O failures become `UncheckedIOException`.

`reconcile(store, checkMetadata)` has two modes (Д30). The full mode (`reconcile(store)`, offline
commands, and a sync whose previous `sync-status.json` is not `completed`) deletes incomplete
message directories, removes indexed keys absent from disk, reads every meta.json to compare the
stored folder path, combined folder/ref, flags, labels and `stableId`, and returns sorted keys missing from the index
or with mismatched identity or flags. The light mode, used after a completed run, compares only
directory keys with document keys and opens no meta.json: a completed run leaves both in step.
A sync run reads meta.json only of messages it removes, moves or changes: flags of retained
messages are compared with the stored index fields (`folderObservations`, returning
`IndexedObservation` records), and move uniqueness looks up documents by `stableId`
(`keysByStableId`) or by Message-ID (`keysByMessageId`: the parsed header field `messageId` or the unstored
`fingerprintId` from the saved fingerprint). Reconciliation distinguishes metadata mismatches
from missing MESSAGE keys so only missing entries require reconstruction from disk.
Matching index identities and flags are left alone.
This closes an interruption after metadata reassignment
before its index write. Interruptions after index commit and before cursor save also resume
with the same destination key and content, without repeating the MIME download. Failed
messages with metadata remain valid without MIME. Deleting `index/` loses no source data:
reconciliation restores headers and body from disk before the runner accesses the source.
`mail-reprocess` also restores processed entries offline, without sign-in.

`cli/MailSyncCommand` owns the source and writer, takes the writer lock before the first network
request and closes the source before the index. `SyncRunner` opens and closes neither; it reports
cumulative `FolderProgress` after each committed batch and final folder reports after all cursors
are saved (or a vanished folder's removals commit). `FolderProgress` lives in `model/`. `SyncService` runs the same runner in
the background; `MailIndexReader` reads the last commit; `mail-reindex` and `mail-reprocess`
rebuild offline.

## Sync status and tool readers

`MessageStore.readSyncStatus` returns an empty Optional without `sync-status.json`;
`writeSyncStatus` uses the same atomic JSON replacement. Only `SyncRunner`, while its caller
holds the writer lock, writes production status. It records running before reconciliation,
latest per-folder progress in first-appearance order, then completed or failed with finishedAt.
`SyncStatus` contains state, pid, startedAt, finishedAt, folders, error and signInRejected.
Folder progress distinguishes `reset` (IMAP UIDVALIDITY invalidated remote refs) from `rescanned`
(EWS recovered an invalid SyncState without invalidating known refs); old JSON without
`rescanned` reads as false. `done` retains its cursor-saved or folder-deleted meaning.
The background summary uses the latest progress per folder: converted new messages, per-message
failures and removed local messages. A failure can leave an unreported partial batch out of those
totals; a close failure can yield a failed summary after completed status was persisted.
Failures use fixed `SyncErrors.describe` text and authentication failures set signInRejected.
A final status-write failure is suppressed onto the original exception. A successful explicit
`mail-sync` clears the rejection flag; MCP starts refuse a persisted rejection. Readers report
interrupted when a running status belongs to a dead pid and no local run exists. See
`docs/tools-agent.md` for the wire contract and recovery.

`MailIndexReader.open` never takes a writer lock, returns empty without a committed index and
opens one snapshot of the latest commit per call. It counts folder messages with a PrefixQuery
on ref, and pages stored MessageCard fields by date descending (missing dates last), then key.
New documents have sorted `keySort` doc values; documents without them still sort by date.
The separate field preserves the `key` field's doc values type NONE.
`current()` checks commit schema. Search, listMessages, getThread and text reads require a current index.
Optional date bounds filter the existing MIME-header `date` LongPoint, with inclusive since and
exclusive until; undated documents are excluded. Date-only search sorts by date descending then
key with score 0 and no snippets. Catalog operations use MESSAGE-only fields or the type term.

`SimpleQueryParser` applies required terms and phrases within one document. Metadata fields
and filter-only queries use MESSAGE. Body and attachment text fields use only CHUNK text.
For `any`, a chunk can combine text or breadcrumb with context. Matches on subject or filename
alone are represented by MESSAGE. Folder filtering combines the MESSAGE ref prefix with an
exact numeric DocValues query for chunks. Sender and date filters also apply before ranking.

Search and sender counts share one matching set. Keep the highest score per owner, breaking
ties by text match, body before attachment, attachment order and ordinal. Group matching
copies in score then key order before paging. Only returned hits load passage text.
`SearchSnippets` uses in-memory `UnifiedHighlighter` with the parsed text query, masking the
source's English field. It filters the whole selected chunk before highlighting. No read
opens MIME, converts attachments or loads adjacent chunks.

`MailIndexReader.thread` scans live MESSAGE documents' stored key, ref, date, from, subject, messageId,
inReplyTo and references in that same snapshot. Local keys and header IDs are separate graph
nodes: a key links to its own usable Message-ID and all usable reply/reference IDs. Matching is case-sensitive;
surrounding whitespace is trimmed. IDs must be nonempty and angle-bracketed without whitespace
or nested brackets. Message-ID must consist of exactly one ID; reply headers contribute all
valid IDs, deduplicated. Invalid/missing headers create no links; a failed card can be a singleton.
The undirected component includes ancestors, descendants and missing-parent siblings; visited
key/ID sets terminate cycles. Deleted documents contribute no links and copies retain their keys.
No subject, participant, date or provider identifier creates a link.
Stored dates sort the complete component ascending, undated last, then key. Copies group
before paging by equal case-sensitive stripped single valid bracketed Message-ID, equal known
stored date and equal nonblank stored from/subject strings. Missing/invalid identity stays
separate. The first member (smallest key for copies sharing a date) represents the group;
the rest appear under `copies` as key/folderKey pairs. Bodies, sizes, folders and flags are
not compared. Search applies the same grouping after query/folder/date filters, with the first
member in its score/date order representing the group; only matching copies are included.
Totals and pagination count groups. No stored copy is merged or deleted, and folder counts
and listMessages still count every MESSAGE. Only the returned page loads full stored card
fields, never bodies or attachment text/MIME for threads.
The exact total is computed before paging. No writer lock, source or pandoc is needed; pages
across calls can change during sync. Thread membership is computed on demand.
