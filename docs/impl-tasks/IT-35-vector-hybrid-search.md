# IT-35 — Optional local embeddings and hybrid mail search

## Goal and prerequisite

Complete Д42 after IT-33 is accepted and recorded and the user approves the
[RT-14](../research/RT-14-local-embedding-models.md) catalog and default.
Read the current code and tests, including the removal of custom word groups in `29a4603`. Add one
optional vector to each of IT-33's existing CHUNK documents and extend `search`. Keep
the same synchronization loop, stored text, direct filters and reading tools.

## Read first

- [Task order](README.md#task-list), [plan](../plan.md) sections 3–4 and
  [decisions](../decisions.md) sections 1–2, especially Д30 and Д42.
- [Storage](../storage-agent.md), [architecture](../architecture-agent.md),
  [tools](../tools-agent.md), [build](../build-config-agent.md),
  [redaction](../redaction-agent.md), [search](../search.md), [commands](../commands.md),
  [clients](../clients.md) and [security](../security.md). Use [RT-07](../research/RT-07-embeddings.md)
  as historical background only.
- Trace the accepted chunk writer, stored reads, BM25 grouping, filtering and snippets,
  `SyncRunner`, `SyncService`, CLI indexing paths, `MailMcpProperties` and their tests.
- Reference `C:\git\lucene-rag-server` at `644ddad`. Inspect `OnnxEmbeddingModel`,
  `IndexBuilder.Batch`, `SearchService.rrfByGroup`, `HuggingFace` and `ModelCatalog`.
  Adapt only the necessary CPU/CUDA, download verification and fusion code. Attribute it in
  Javadoc. Do not copy model defaults or use stashed code.

## What to build

### 1. Implement the approved local model catalog and manual model loading

- Use the approved [RT-14](../research/RT-14-local-embedding-models.md) results.
  Keep a built-in catalog with one fixed default model in code: **`user2-small`**
  (`Pood666/USER2-small` @ `d89a03d851150c462f6db888b81d3b8d9aa0e7f3`, verified against
  `deepvk/USER2-small`, `vectorVersion = user2-small-v1`, `maxTokens = 4096`,
  `search_query: ` / `search_document: `, `sentence_embedding` + L2 norm, `cpuBatchSize = 1`,
  `cudaBatchSize = 4`). Store its ID, vector version, file pins and required inference parameters
  together so adding another built-in model later requires only a catalog entry.
- Also support optional manually installed local ONNX models outside the built-in catalog:
  when `MAIL_MCP_EMBEDDING_MODEL=<id>` is a valid single-segment directory name (not `none` and
  not in the built-in catalog), load `<data-dir>/models/<id>/` with `model.json`
  (`vectorVersion`, `maxTokens`, optional `queryPrefix`/`passagePrefix`, `pooling` `"mean"`/`"cls"`,
  optional `cpuBatchSize`/`cudaBatchSize` defaulting to `1`/`4`), `model.onnx` (plus any external
  weight files in that directory) and `tokenizer.json`. Never download non-catalog models.
  Reject invalid IDs (path traversal, slashes, blanks) and missing or invalid `model.json`/files clearly.
  No arbitrary remote repositories, global model registry file or provider framework.
- Use only explicitly supplied local weights for real-model tests. Verify `user2-small`
  against the research results. Report gaps.
- Automatically limit ONNX CPU inference threads using the approved RT-14 formula:
  `Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2))` with
  `interOpNumThreads = 1`. Apply it to explicit CPU and CPU fallback
  in `auto`. No user setting. Test small and large processor counts and a minimum of one thread.
- Ship one server JAR for CPU and optional NVIDIA CUDA. Use
  `com.microsoft.onnxruntime:onnxruntime_gpu:1.20.0` and
  `ai.djl.huggingface:tokenizers:0.40.0` from the version catalog, matching the reference
  version pins. Verify CPU execution without CUDA libraries and check the packaged
  runtime on supported platforms. Report any
  incompatibility before adding another dependency.

### 2. First use and inference

- Use `MAIL_MCP_EMBEDDING_MODEL` in Spring and CLI. Omission selects the catalog default (`user2-small`).
  Accept a built-in catalog ID, a valid single-segment custom local model ID, or `none`;
  reject invalid IDs (empty/whitespace, path separators, `..`, invalid characters). Use one selected model across
  connections in each process. With `none`, preserve lexical search and reads without
  weights, network requests or native model initialization. Keep inference in process.
- Use `MAIL_MCP_ONNX_DEVICE` in Spring and CLI. Default `auto` tries CUDA device 0
  when available and falls back to CPU if CUDA is unavailable or fails to initialize.
  Explicit `cpu` selects CPU. Explicit `cuda` or `cuda:<id>` requires the chosen GPU.
  Select the device when opening the session. Do not retry inference on another device.
  Changing devices alone requires no reindex and never changes the selected model.
- With vectors enabled, prepare the selected model on first use by `sync`, `mail-sync`,
  `mail-reindex` or `mail-reprocess`. Both sync paths must finish preparation before
  contacting the mailbox. For a built-in catalog model (`user2-small`), automatically fetch only
  missing or corrupt files under `<data-dir>/models/<model-id>/` and verify manually installed
  files there as well. For a custom local model outside the built-in catalog, never download:
  require `model.json`, `model.onnx` and `tokenizer.json` to be present and valid under
  `<data-dir>/models/<model-id>/` and fail clearly if missing or malformed.
  Pin a trusted HTTPS source, immutable revision, file sizes and SHA-256
  digests for the selected export and tokenizer. Verify SHA-256 on download and before
  the first model load in each process, including a first load for hybrid search.
  Reuse the loaded session without rehashing files on later calls. Only indexing may
  repair files. On a size or digest mismatch during indexing, download
  a replacement once to a temporary file. Verify it before atomically replacing the old
  file. If download or verification fails, keep the old file untouched, discard the
  temporary file and stop indexing without retrying or using the corrupt file. Handle
  interruptions without exposing partial files. Before downloading, take a blocking
  `FileChannel.lock()` on a lock file in the selected model directory. Recheck files
  under the lock so waiting processes reuse verified downloads. Release the lock after
  publication or failure. Coordinate concurrent callers within the same JVM before
  acquiring the file lock. No mailbox data
  or credentials in requests. Never fetch at startup or from a reading tool. Disable
  native library telemetry and implicit downloads. No separate install command.
- Check the model before replacing a usable index in a full vector rebuild.
  Initialize one shared model on first
  use per process, even under concurrent calls. Keep the tokenizer and ONNX session
  across operations and connections until shutdown or CLI exit. No idle eviction.
  Release partially initialized resources on failure. Keep stdout clean.
- Use one process-local lock on the shared model for a single inference batch at a time
  across all connections. A hybrid query uses the same lock for its query embedding.
  Release it after each batch, including on failure. Keep mailbox I/O, Lucene operations
  and lexical reads outside the lock. No queue, scheduler or query priority.
- Use model-specific prefixes, tokenization, attention masks, pooling, normalization and
  output dimension verified for the selected export. For USER2 start with
  `search_query: ` and `search_document: `, masked mean pooling of token states and L2
  normalization. Do not pool an already pooled export again. Reject malformed vectors.
- Format body inputs as subject, heading path and text. Format attachment inputs as
  original display name when present, heading path and text. Exclude the enclosing
  subject, stored numeric filename prefix and mailbox metadata from attachment inputs.
  Keep BM25 subject context for both. Use the raw query with the model's query prefix.
- Right-truncate only model input to the verified token limit including context, prefix
  and special tokens (`4096` for `user2-small`, or `maxTokens` from `model.json` for custom models; pass both
  `modelMaxLength` and `optMaxLength` to DJL `HuggingFaceTokenizer`). Count embedded and truncated
  chunks per indexing run and report summary counts in server logs and CLI output without
  storing truncation flags in Lucene or exposing them in MCP. No token
  windows or second splitter. Preserve full text in Lucene and stable chunk ordinals.

### 3. Publish by message

- Use the model's CPU and CUDA batch sizes (`user2-small`: CPU `1`, CUDA `4` from RT-14;
  custom models: optional `cpuBatchSize`/`cudaBatchSize` from `model.json`, defaulting to `1`/`4`), with no
  environment override. Choose the size for the actual device after session initialization,
  including CPU fallback in `auto`. Batch only within a message. Add a cosine
  `KnnFloatVectorField` (`float32`, default Lucene codec, no quantization) to
  each CHUNK before atomic publication. Keep the existing commit cadence and one writer.
  A metadata change or move preserves existing vectors. No embedding reuse
  between messages, vector lookup by text hash or disk cache. Revisit only after measurements.
- Store the selected model's unique human-readable version (for example `user2-small-v1`)
  as `vectorVersion` alongside the schema in Lucene commit data. Omit it for lexical indexes.
  Bump it manually for incompatible changes to the model, tokenizer, input formatting,
  pooling or normalization. Do not compute a configuration fingerprint. Keep file integrity
  checks separate. A fresh index may start with vectors.
  For an existing index, compare the stored version with the expected value
  (selected catalog version when enabled, absent when disabled). A mismatch in either direction
  or a version change requires explicit `mail-reindex <connection>`. Refuse sync and
  `mail-reprocess` before modifying the index or signing in. Never trigger an automatic
  rebuild for a vector mismatch. Keep lexical reads available on a compatible schema.
  Never rebuild on a read.
- Vectorize an existing archive through the existing full `mail-reindex` path from
  originals. Reuse `SyncRunner.restore` and the same per-message indexing code as sync.
  Keep commits every 100 messages and at the end. Preserve normal recovery of missing
  entries. Do not add a pass over existing Lucene chunks or track upgrade progress separately.
- **One message fails to embed.** Log one safe warning and keep its converted state.
  Discard any vectors computed for that message and atomically publish all its full-text
  chunks without vectors. Continue with the next message. The message remains readable
  and eligible for BM25, including the lexical branch of hybrid search. Other messages
  retain their vectors. Do not store a pending marker or retry automatically, including
  on subsequent syncs. An explicit `mail-reindex` can recompute vectors from originals.
- **Model unavailable.** A download, verification or initialization failure stops the
  indexing operation with one clear error. Preserve committed work and normal recovery.
  Do not treat global failures as isolated message failures. Do not classify
  storage errors or cancellation as embedding errors. Never retry mailbox sign-in or log
  model inputs, queries, message content or credentials.

### 4. Search

- Add optional `mode` to `search` with two accepted values, `lexical` and `hybrid`.
  With no mode, use `hybrid` when vectors are enabled, the query is nonblank and the
  field is `any` (including omitted), `body` or `attachmentText`. Otherwise use `lexical`.
  Explicit `lexical` always keeps IT-33's syntax, exact totals and filter-only behavior.
  Reject explicit `hybrid` without these prerequisites and reject unknown modes, including
  `vector`. Pure vector retrieval is internal to fusion and model tests. Keep `summarizeSenders` lexical.
- If the model is missing, corrupt, incompatible with the index or cannot initialize,
  an omitted mode falls back to the full IT-33 BM25 search on a readable index.
  Return `mode=lexical`, `totalIsExact=true` and normal lexical pagination. Explicit
  `hybrid` returns an actionable error. Never download or repair files during search.
- Use one committed snapshot. Apply source, folder, sender and date constraints directly
  to eligible CHUNK documents inside `KnnFloatVectorQuery`. Request k=500 once, independent
  of paging. No retries to fill pages. Do not restrict the lexical branch to chunks
  with vectors. Metadata-only matches remain eligible under IT-33's field rules.
- In each branch take the best hit per owner and group matching copies before ranking.
  Keep up to 100 groups per branch. Hybrid uses one query and reciprocal rank fusion
  by group identity. Sum `1 / (20 + rank)` over present branches with one-based ranks.
  Prefer the passage with the larger contribution, lexical on ties. If only one branch
  has a passage, use it. Keep owner, attachment and ordinal together. Preserve stable
  ordering and eligible copies. Return at most 100 groups for hybrid.
- Return the effective `mode` and `totalIsExact` on the search result. Keep the existing
  hit schema. For lexical searches set `totalIsExact=true`.
  For hybrid, page over the bounded final set, set `total` to its size before
  paging and `totalIsExact=false`. A nearest neighbor need not be relevant. Show safe
  context from the winning chunk without invented highlights. Preserve IT-33's per-chunk
  filtering and exact navigation. Never return vectors or formatted model input.

## Files

- `gradle/libs.versions.toml`, `build.gradle.kts`, `THIRD_PARTY_NOTICES.md` and
  `src/main/resources/application.yml`.
- Under `src/main/java/mail/mcp/`, add only necessary classes in `embedding/`. Change
  affected `config/`, `index/`, `model/`, `api/`, `tools/SearchTools.java`, `sync/`, `cli/`
  and `MailMcpServerApplication.java` for wiring, indexing, search and lifecycle.
  No changes to the archive, converters or mailbox protocols.
- Affected tests under `src/test/java/mail/mcp/` and synthetic resources under
  `src/test/resources/`. No weights in the repository. Only the documents below.

## Tests

Use deterministic fake embeddings, synthetic inputs and loopback downloads. Exercise
real Lucene filtering, grouped ranking and stored reads. Add these exact methods.

| Class | Method | Required evidence |
|---|---|---|
| MailMcpPropertiesTest | vectorsEnabledByDefault | CLI and Spring agree on the default model (`user2-small`) and `auto` device. Check built-in selection, valid custom local model IDs, rejected invalid IDs and `none` without weights, native initialization or downloads |
| ModelFilesTest | fetchesMissingFilesOnlyOnIndexing | Only the selected built-in model on first use by the four indexing paths, before mailbox access on both sync paths. Verify manual installation of built-in and custom (`model.json`) models, offline reuse, no downloads for custom models and no startup or read downloads. Concurrent callers in one JVM and separate processes sharing a directory fetch each missing file only once on success. |
| ModelFilesTest | rejectsIncompleteOrMismatchedFiles | Detect same-size corruption before first load, including on reads. Verify no rehash on session reuse. Replace corrupt files only after successful verification during indexing. A bad or interrupted download leaves the existing file intact or the missing file absent. Verify one attempt, no use of corrupt data and no repair on reads. |
| LocalEmbeddingTest | sharesModelUntilShutdown | No initialization at startup or for lexical reads. Concurrent first use initializes once. Operations across connections reuse the session until shutdown. Release resources on shutdown or failed initialization. |
| LocalEmbeddingTest | serializesInferencePerBatch | Concurrent indexing and query calls never overlap inference. Release the lock between batches and after a failed batch. No assumption about acquisition order. |
| LocalEmbeddingTest | selectsDeviceAtSessionOpen | Default auto uses CUDA when available and falls back to CPU on initialization failure. Explicit CPU bypasses CUDA. Explicit CUDA honors the device ID and fails clearly when unavailable. Device selection leaves vector version unchanged. |
| LocalEmbeddingTest | formatsAndTruncatesOnlyModelInput | Body vs attachment subject, special tokens, embedded and truncated counts, full tail searchable and readable |
| LocalEmbeddingTest | preservesBatchOrderAndNormalizes | Catalog batch sizes by model and actual device, including CPU fallback. Padding, shapes, invalid outputs and stable input order |
| MailIndexTest | movesPreserveVectors | Direct folder filter changes without inference. Deletes remove all chunks |
| SyncRunnerTest | embeddingFailureKeepsLexicalChunks | Fail after a successful batch. After commit and reopen all chunks remain readable and searchable by BM25 and the lexical branch of hybrid, with no vectors for that message. The next message has vectors. |
| SyncRunnerTest | unchangedSyncDoesNotRetryEmbedding | One safe warning on failure. No second attempt in the same run or on an empty delta. No duplicate chunks. |
| MailReindexCommandTest | requiresFullRebuildForModelChange | Check the commit key, model switch, enabling, disabling and version mismatch. No automatic rebuild or mixed search. Preserve lexical reads. Full rebuild from originals |
| MailReindexCommandTest | stopsOnceWhenModelCannotLoad | One error before index replacement. No per-message fallback |
| MailIndexReaderTest | prefiltersNearestChunksDirectly | Closer excluded hits and combined source, sender, folder and date bounds |
| MailIndexReaderTest | fusesGroupRanksOnce | Copies, different winning passages, metadata-only and lexical hits without vectors, ties and RRF arithmetic |
| SearchToolsTest | pagesFixedVectorCandidates | Single k=500 call even with a crowded document, stable bounded hybrid totals, exact lexical totals, effective mode and totalIsExact for both modes, unchanged hit schema |
| SearchToolsTest | validatesModesAndOpensWinningChunk | Default selection with vectors on and off, filter-only and metadata defaults, explicit lexical override, rejected vector mode and invalid hybrid requests, missing model, same attachment and ordinal, no network on reads |
| SearchToolsTest | fallsBackOnlyForImplicitHybrid | Unavailable or incompatible model with omitted mode gives the same hits, exact totals and paging as explicit lexical, including beyond 100 groups. Explicit hybrid fails clearly. No download or repair. |
| OutputRedactionTest | filtersSemanticPassageBeforeShortening | Per-chunk masking with unchanged ranks and original file identifiers |
| LocalEmbeddingTest | checksSelectedCpuModel | Opt-in only with explicitly supplied local weights. Synthetic Russian retrieval, dimensions, norms and batch consistency |

Run `.\gradlew.bat build`. Report skips and measured results in the
[shared report](README.md#implementation-report-the-final-message-of-an-implementation-session).
Distinguish synthetic logic checks from actual model and packaged runtime verification.

## Documents

Update [overview](../../README.md), [clients](../clients.md), [commands](../commands.md),
[search](../search.md), [security](../security.md), [architecture](../architecture-agent.md),
[build configuration](../build-config-agent.md), [storage](../storage-agent.md) and
[tools](../tools-agent.md). Explain platform and CPU/CUDA requirements, the built-in `user2-small` default (`maxTokens = 4096`),
selection and opt-out, automatic outbound download for built-in models, offline placement and manual
custom ONNX models (`model.json`, no auto-download), explicit rebuilds for setting or version changes,
isolated embedding failures and bounded semantic results.

## Do not

No model command, separate GPU build, additional GPU framework, external inference, vector cache, additional index,
JoinUtil, queue, model migration, new sync phases, extra MCP tools, changes to `listConnections`/`syncStatus` schemas or changes to IT-33
chunk boundaries. Do not run real-mail checks, edit planning files or commit.
