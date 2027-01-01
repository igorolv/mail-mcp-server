# IT-33 — Index and read mail by chunk

## Goal

Implement the lexical and reading part of Д42 against `61819d0`. Keep the existing sync
algorithm. A hit on a passage in a large attachment must open that passage directly.
Make this stage usable on its own. IT-35 will add vectors.

## Read first

- [Plan](../plan.md) sections 3–4, [decisions](../decisions.md) sections 1–2 and
  [storage](../storage-agent.md), especially the planned chunk index and reconciliation.
- [Architecture](../architecture-agent.md), [MIME](../mime-agent.md), [tools](../tools-agent.md),
  [redaction](../redaction-agent.md), [build](../build-config-agent.md),
  [search](../search.md), [commands](../commands.md) and [security](../security.md).
  Read the sections relevant to conversion, catalog writes, reads and tests.
- Under `src/main/java/mail/mcp/`, trace `MessageProcessor`, `Processed`, `SyncRunner`,
  `MailReindexCommand`, `MailReprocessCommand`, `MessageStore`, `MimeReader`, `Containers`,
  `AttachmentText`, `MailIndex`, `MailIndexReader`, `SearchField`, `MailAnalyzers`,
  `SearchSnippets`, `MailTools`, `SearchTools`, their records and corresponding tests.
- In `C:\git\lucene-rag-server` at commit `644ddad`, inspect `MarkdownReader`,
  `HeadingSplitter`, `TextParts` and their tests. Adapt only relevant algorithms.
  Cite the project and revision in Javadoc. Do not edit that checkout or use stashed code.

## What to build

### 1. Change the per-message data, keep the flow

1. Keep session ownership, one sign-in, discovery, move matching, retries, folder progress,
   commit cadence, cursor writes and recovery. Each new message goes through download,
   conversion and indexing in the current loop. No separate preparation or indexing pass.
2. Keep `message.eml`, unchanged `meta.json` and original attachments. Reuse MIME selection,
   container handling, naming, converters and limits. Pandoc already returns text in memory.
   Replace aggregate text in `Processed` with ordered chunk records alongside metadata
   and `MailMessage`. Never write or read generated `body.md`, attachment sidecars or
   `chunks.jsonl`. Ignore old sidecars. Preserve original Markdown attachments.
3. Rebuild converted content from saved MIME and original attachments using the same
   conversion and chunking logic. Keep `mail-reindex` local and avoid rewriting originals
   or metadata for converted entries. Keep `mail-reprocess` for explicit re-extraction.
   Preserve downloaded recovery and failed metadata-only records. Report unavailable
   originals without inventing text or fetching mail. No mandatory archive migration.
4. Keep Д30's light reconciliation on unchanged runs. For existing entries with only
   changed metadata, update indexed metadata without loading or converting content.
   Distinguish those from missing entries that require a full local reconstruction.

### 2. Split each source independently

- Use a small `MarkdownChunker` in `convert/`. Give a nonblank body and each nonblank
  attachment text its own zero-based numbering. At most 16,000 UTF-16 code units per
  chunk. If the entire source fits, return one unchanged chunk regardless of headings.
  No text means zero chunks. Keep the attachment descriptor in either case.
- For longer sources use Markdown sections at h2, keeping deeper headings with their
  section, respecting fences, retaining the introduction and preserving the heading
  path as `breadcrumb`. Split oversized pieces at paragraph breaks, then line ends,
  whitespace and finally code point boundaries. Prefer whole table rows where possible.
  Plain text uses the same length rules. No YAML parsing, template engine or overlap.
- Preserve the original characters, headings and separators exactly once and in order.
  Concatenating the unfiltered stored text for a source must reproduce the converter
  output. Never insert context into that text. Test short and long multi-heading inputs.

### 3. One Lucene index

- Bump the schema once. Retain the usual schema and word-form rebuild path. Use
  independent MESSAGE and CHUNK documents with a common exact owner key and a distinct
  MESSAGE-only update term. Publish each full set atomically by owner, for example
  with `updateDocuments`. Deletion and replacement must remove every obsolete chunk.
- MESSAGE holds the existing catalog and searchable metadata, structured headers,
  thread identifiers and ordered attachment descriptors including parent, inline status,
  exact filename and display name. Store source counts. Remove aggregate content fields.
  Restrict catalog scans, counts, reconciliation, flags, moves, lists and threads to
  MESSAGE. Never interpret a CHUNK as a mail or size catalog results by all chunk docs.
- Store each CHUNK once with source, exact attachment file when applicable, ordinal,
  optional breadcrumb and original text. Support exact lookup by owner, source, file and
  ordinal. Index text in the existing Russian and English analyses. Separately index
  subject on all chunks, breadcrumb when present and the attachment's own filename.
- Duplicate the normalized sender address terms and message date on chunks. Store the
  numeric part of the stable local folder key in a dedicated NumericDocValues-only field
  from creation. Filter directly using an exact DocValues query. On a folder move update
  that field for all owned chunks with one term-based DocValues update and replace MESSAGE
  before the same commit. A path rename with the same key, flags or labels affects only
  MESSAGE. Keep the key and text unchanged. Test recovery from a partial metadata update.

### 4. Search and reading

- Keep existing syntax, analyzers, word forms, query limits and connection isolation.
  Use one committed snapshot. Apply folder, exact sender and date filters to each eligible
  document type before ranking. No JoinUtil or post-filtered top-K.
- Filter-only and metadata field queries use MESSAGE. `body` and `attachmentText` require
  all terms in one chunk's own text of that source. For `any`, match one MESSAGE's
  metadata or one CHUNK including its context. Subject and chunk terms can combine.
  Two chunks cannot satisfy one AND query together. Phrases cannot span fields or chunks.
- Use the best matching hit per owner. Do not sum repeated subject matches. Break ties
  consistently by text match, body before attachment, attachment order and ordinal.
  Preserve existing copy identity, key tie-breaks, exact totals and paging after grouping.
  Share the matching set with `summarizeSenders`. Render only returned hits. Include
  `snippetChunk`, optional `breadcrumb` and existing attachment coordinates for a passage.
  Omit passage coordinates for metadata-only results. Keep date-only behavior.
- `getMessage` and `getAttachment` accept optional `chunk` (default 0). Return one stored
  `body` or `text`, `chunk`, `totalChunks`, optional `breadcrumb` and nullable `nextChunk`.
  Repeat headers and attachment descriptors with counts on message reads. For an empty
  source accept 0 and return count 0 without text or continuation. Reject negative and
  out-of-range ordinals and unknown files. Remove character paging, whole-text lengths
  and `textPath` for these reads. Keep list, thread, search and sender pagination.
- Read text and descriptors from Lucene only. Preserve `localPath`, exact lookup filenames
  and `path` for existing originals. An agent must be able to save a body by following
  `nextChunk` and copy available files from `getMessage`. No new export tool.
- When enabled, apply existing redaction independently to the entire selected chunk
  before shortening or highlighting. Filter display metadata and breadcrumbs separately.
  Never read neighbors. A split secret can escape detection. Preserve raw ranking and
  identifiers. Update MCP descriptions and schemas.

## Files

Under `src/main/java/mail/mcp/`, change only affected classes in `index/`, `api/`,
`tools/` and `model/` (leave `MessageMeta` unchanged), `store/MessageStore.java`,
`sync/{MessageProcessor,Processed,SyncRunner}.java`, and the two offline commands in
`cli/`. Add the splitter and its helpers in `convert/`. Limit runner edits to data handoff,
restoration and metadata updates. Adapt affected tests under `src/test/java/mail/mcp/`
and only the documents below. Replace obsolete sidecar, text paging and aggregate-search
assertions with equivalent new-contract coverage. Keep the search control set and thresholds.

## Tests

Use synthetic local fixtures. Add these exact test methods.

| Class | Method | Required evidence |
|---|---|---|
| MarkdownChunkerTest | keepsShortSourcesWhole | Short multi-heading input, blank input and exact boundary |
| MarkdownChunkerTest | splitsLongSourcesWithoutLosingText | Headings, fences, tables, long lines, Unicode and exact concatenation |
| MessageProcessorTest | convertsWithoutTextSidecars | Original Markdown and nested attachments retained, unchanged metadata format, no generated text files |
| MailReindexCommandTest | rebuildsChunksFromOriginals | Old schema, no required migration, stale sidecars ignored, missing MIME and failed entries handled |
| SyncRunnerTest | indexesEachMessageBeforeContinuing | Existing session and cursor order, recovery without another download, unchanged run stays light |
| MailIndexTest | replacesAllChunksByOwner | One body and 15 attachment chunks give 17 docs but one message. Shorter replacement and deletion leave no orphans |
| SyncRunnerTest | movesChunksWithoutReconversion | All chunk folder values change, metadata updates preserve text and recovery repairs interruptions |
| MailIndexReaderTest | filtersChunksWithoutJoin | Combined sender, date and folder, unknown dates, move and renamed folder |
| MailIndexReaderTest | requiresOneMatchingChunk | Subject plus content, different chunks, phrase boundaries, strict fields and metadata-only matches |
| SearchToolsTest | groupsChunksBeforeCopiesAndPaging | Stable winner, exact totals, sender counts agree, no duplicated messages |
| AttachmentSnippetTest | opensMatchedAttachmentChunk | Later passage, duplicate display names, exact file and ordinal, no MIME reads |
| MailToolsTest | readsChunksAndPreservesOriginalPaths | Whole body via nextChunk, original paths, empty sources, invalid ordinals and missing files |
| OutputRedactionTest | redactsOneChunkAtATime | Independent detection, filtered snippet and breadcrumb, stable lookup keys |
| McpStdioServerTest | exposesOnlyChunkTextNavigation | New arguments and result schemas, unchanged search paging |

Run `.\gradlew.bat build` and report skipped tests and `SearchControlSetTest` results.
Explain any changed matches. Follow the [shared report](README.md#implementation-report-the-final-message-of-an-implementation-session).

## Documents

Update [overview](../../README.md), [search](../search.md), [commands](../commands.md),
[security](../security.md), [architecture](../architecture-agent.md), [storage](../storage-agent.md),
[MIME](../mime-agent.md), [tools](../tools-agent.md) and [redaction](../redaction-agent.md).
Document the boundary limitation and a search-to-read example. Leave Д42 open for IT-35
at recording. Keep future vector behavior separate from current behavior.

## Do not

No vectors, pending markers, new dependencies, model settings, migration, extra archive
files, format versions, separate sync phases, session ownership changes, Block Join,
second index or cross-chunk redaction. No real mail, commits or edits to planning files.
