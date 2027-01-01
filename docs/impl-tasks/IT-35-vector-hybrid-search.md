# IT-35 — Optional local embeddings and hybrid mail search

## Goal and prerequisite

Complete Д42 after IT-33 is accepted and recorded. This brief was drafted from `61819d0`
and the revised design. Read the actual accepted code and tests before editing. Add one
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
  Adapt the necessary CPU, download verification and fusion code only. Attribute it in
  Javadoc. Do not copy model defaults or use stashed code.

## What to build

### 1. Select one model on CPU evidence

- Target analysts' and developers' office machines with modest CPUs, no usable GPU and
  other applications running. Prioritize CPU time, memory, Russian retrieval, adequate
  context and reliable local Java execution. Try [USER2-small](https://huggingface.co/deepvk/USER2-small)
  first. Verify the actual ONNX export, tokenizer, provenance, redistribution terms and
  runtime compatibility. A matching name on a third-party export is insufficient evidence.
- Further research and model choice are explicitly in scope. Compare [USER2-base](https://huggingface.co/deepvk/USER2-base)
  if quality or export availability warrants it and [multilingual-e5-small](https://huggingface.co/intfloat/multilingual-e5-small)
  if CPU cost warrants it. Other suitable local models may be considered. Ship one model,
  with no provider framework. Record the choice, sources, revision, tradeoffs and gaps.
- Use synthetic Russian mail, paraphrases, long technical text and tables. Compare lexical,
  semantic and hybrid top results for known targets. Report CPU, thread count, model load,
  batch throughput, query latency, peak memory and truncations where measured. Avoid
  saturating all cores by default. Label unmeasured claims. Use only locally supplied
  weights for tests. Research must never involve real mail.
- For the CPU implementation use `com.microsoft.onnxruntime:onnxruntime:1.20.0` and
  `ai.djl.huggingface:tokenizers:0.40.0` from the version catalog, matching the reference
  version pins with the CPU artifact. Verify against the chosen export. Report any
  incompatibility before adding another dependency.

### 2. First use and inference

- Add a single opt-in setting `MAIL_MCP_VECTORS` (default false) to Spring and the CLI
  environment path. Disabled mode must keep IT-33 working without weights, network
  requests or native model initialization. Keep inference in process and CPU-only.
- On the first enabled indexing operation needing the model, automatically fetch missing
  files into a shared model directory under `resolvedDataDir()`. Accept locally preinstalled
  verified files. Pin a trusted HTTPS source, immutable revision, file sizes and SHA-256
  digests for the selected export and tokenizer. Verify before atomic publication. Handle
  interruption and simultaneous first use without exposing partial files. No mailbox data
  or credentials in requests. Never fetch at startup or from a reading tool. Disable
  native library telemetry and implicit downloads. No separate install command.
- Check the model before replacing a usable index in a full vector rebuild. A missing
  model during a read gives an actionable error. Reuse initialized resources safely
  across calls and close them on shutdown or failure. Keep stdout clean.
- Use model-specific prefixes, tokenization, attention masks, pooling, normalization and
  output dimension verified for the selected export. For USER2 start with
  `search_query: ` and `search_document: `, masked mean pooling of token states and L2
  normalization. Do not pool an already pooled export again. Reject malformed vectors.
- Format body inputs as subject, heading path and text. Format attachment inputs as
  original display name when present, heading path and text. Exclude the enclosing
  subject, stored numeric filename prefix and mailbox metadata from attachment inputs.
  Keep BM25 subject context for both. Use the raw query with the model's query prefix.
- Right-truncate only model input to the verified token limit including context, prefix
  and special tokens (8192 for USER2, 512 for E5-small). Count truncations. No token
  windows or second splitter. Preserve full text in Lucene and stable chunk ordinals.

### 3. Publish and retry by message

- Embed in CPU-sized batches within a message. Add a cosine `KnnFloatVectorField` to
  each CHUNK before atomic publication. Keep the existing commit cadence and one writer.
  A metadata change or move preserves vectors and the pending marker. No embedding reuse
  between messages, vector lookup by text hash or disk cache. Revisit only after measurements.
- Store one model identity per index in commit data alongside schema and word forms.
  Include the pinned files and formatting version. A fresh index may start with vectors.
  Enabling vectors on an existing lexical index or changing the model requires full
  `mail-reindex` from originals. Prevent mixed vector spaces. Keep lexical reads
  available. Never rebuild on a read.
- **One message fails to embed.** Log one safe warning, keep its normal converted state,
  publish all its full-text chunks without vectors and mark only MESSAGE with an indexed
  `vectorPending=true`. No partial vector set for that message. Continue with the next
  message. Pending messages do not invalidate the index or require a full rebuild.
  Vector and hybrid search continue using all available vectors for the current model.
  The pending message remains readable and searchable by BM25, including the lexical
  branch of hybrid.
- **Next requested sync.** Select previously pending keys from Lucene once, even with no
  remote changes. Retry only still-live pending messages with the same model, at most
  once per run. Use stored text and context without MIME reads, Pandoc, network mailbox
  calls for the retry or a full scan. Atomically replace the owner's chunks with vectors
  and clear the marker on success. A repeat failure leaves the existing set intact.
  Never resurrect a removed message or retry a fresh failure in the same run.
- **Model unavailable.** A download, verification or initialization failure stops the
  indexing operation with one clear error. Preserve committed work and normal recovery.
  Do not convert a global failure into thousands of pending messages. Do not classify
  storage errors or cancellation as embedding errors. Never retry mailbox sign-in or log
  model inputs, queries, message content or credentials.

### 4. Search

- Add optional `mode` to `search`. Omitted or `lexical` keeps IT-33's exact totals,
  syntax and filter-only behavior. Explicit `vector` and `hybrid` require a nonblank query
  and `any`, `body` or `attachmentText`. Reject unsupported combinations, disabled vectors
  and incompatible models clearly. Keep `summarizeSenders` lexical.
- Use one committed snapshot. Apply source, folder, sender and date constraints directly
  to eligible CHUNK documents inside `KnnFloatVectorQuery`. Request k=500 once, independent
  of paging. No retries to fill pages. Do not restrict the lexical branch to chunks
  with vectors. Metadata-only matches remain eligible under IT-33's field rules.
- In each branch take the best hit per owner and group matching copies before ranking.
  Keep up to 100 groups per branch. Hybrid uses one query and reciprocal rank fusion
  by group identity. Sum `1 / (20 + rank)` over present branches with one-based ranks.
  Prefer the passage with the larger contribution, lexical on ties. If only one branch
  has a passage, use it. Keep owner, attachment and ordinal together. Preserve stable
  ordering and eligible copies. Return at most 100 groups for vector or hybrid.
- Expose `mode`, `totalIsExact` and hit `matchedBy` (`lexical`, `vector`, `both`).
  For semantic modes page over the bounded final set, set `total` to its size before
  paging and `totalIsExact=false`. A nearest neighbor need not be relevant. Show safe
  context from the winning chunk without invented highlights. Preserve IT-33's per-chunk
  filtering and exact navigation. Never return vectors or formatted model input.

## Files

- `gradle/libs.versions.toml`, `build.gradle.kts`, `THIRD_PARTY_NOTICES.md` and
  `src/main/resources/application.yml`.
- Under `src/main/java/mail/mcp/`, add only necessary classes in `embedding/`. Change
  affected `config/`, `index/`, `model/`, `api/`, `tools/SearchTools.java`, `sync/`, `cli/`
  and `MailMcpServerApplication.java` for wiring, indexing, retry, search and lifecycle.
  No changes to the archive, converters or mailbox protocols.
- Affected tests under `src/test/java/mail/mcp/` and synthetic resources under
  `src/test/resources/`. No weights in the repository. Only the documents below.

## Tests

Use deterministic fake embeddings, synthetic inputs and loopback downloads. Exercise
real Lucene filtering, grouped ranking and stored reads. Add these exact methods.

| Class | Method | Required evidence |
|---|---|---|
| MailMcpPropertiesTest | vectorsAreOptIn | CLI and Spring agree. Disabled mode needs no model |
| ModelFilesTest | fetchesMissingFilesOnlyOnIndexing | First use, verified offline reuse, concurrent calls, no startup or read downloads |
| ModelFilesTest | rejectsIncompleteOrMismatchedFiles | Integrity failure and interrupted download leave no partial final file |
| LocalEmbeddingTest | formatsAndTruncatesOnlyModelInput | Body vs attachment subject, special tokens, full tail searchable and readable |
| LocalEmbeddingTest | preservesBatchOrderAndNormalizes | Padding, shapes, invalid outputs and stable input order |
| MailIndexTest | movesPreserveVectorsAndPending | Direct folder filter changes without inference. Deletes remove all chunks |
| SyncRunnerTest | retriesPendingFromLuceneOnly | After commit and reopen, the pending message is readable and matches BM25 and lexical hybrid hits. Other messages still match vector and hybrid searches. An empty delta retries only the pending message from stored text and clears its flag atomically without reindexing the archive |
| SyncRunnerTest | repeatedFailureKeepsPending | One warning per attempt, no immediate retry or duplicate chunks, deletion wins |
| MailReindexCommandTest | requiresFullRebuildForModelChange | Lexical upgrade and model mismatch, no mixed search. Full rebuild from originals |
| MailReindexCommandTest | stopsOnceWhenModelCannotLoad | One error before index replacement. No per-message pending flood |
| MailIndexReaderTest | prefiltersNearestChunksDirectly | Closer excluded hits and combined source, sender, folder and date bounds |
| MailIndexReaderTest | fusesGroupRanksOnce | Copies, different winning passages, metadata-only and pending lexical hits, ties and RRF arithmetic |
| SearchToolsTest | pagesFixedVectorCandidates | Single k=500 call even with a crowded document, stable bounded totals and exact lexical totals |
| SearchToolsTest | validatesModesAndOpensWinningChunk | Invalid inputs, missing model, same attachment and ordinal, no network on reads |
| OutputRedactionTest | filtersSemanticPassageBeforeShortening | Per-chunk masking with unchanged ranks and original file identifiers |
| LocalEmbeddingTest | checksSelectedCpuModel | Opt-in only with explicitly supplied local weights. Synthetic Russian retrieval, dimensions, norms and batch consistency |

Run `.\gradlew.bat build`. Report skips and measured results in the
[shared report](README.md#implementation-report-the-final-message-of-an-implementation-session).
Distinguish synthetic logic checks from actual model and packaged runtime verification.

## Documents

Update [overview](../../README.md), [clients](../clients.md), [commands](../commands.md),
[search](../search.md), [security](../security.md), [architecture](../architecture-agent.md),
[build configuration](../build-config-agent.md), [storage](../storage-agent.md) and
[tools](../tools-agent.md). Explain CPU requirements, automatic outbound model download,
offline placement, model changes, pending recovery and bounded semantic results.

## Do not

No model command, GPU framework, external inference, vector cache, additional index,
JoinUtil, queue, model migration, new sync phases, extra MCP tools or changes to IT-33
chunk boundaries. Do not run real-mail checks, edit planning files or commit.
