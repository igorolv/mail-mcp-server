# RT-14 — Select local embedding models for mail search

**Research brief, 2027-01-01. Results pending.** Run in a separate session before
[IT-35](../impl-tasks/IT-35-vector-hybrid-search.md). Recommend a small built-in catalog
and one default suitable for ordinary office CPUs. The user approves the selection.

## Read first

1. [AGENTS.md](../../AGENTS.md), [plan](../plan.md) sections 3–4 and
   [decisions](../decisions.md) sections 1–2, especially Д42.
2. [IT-35](../impl-tasks/IT-35-vector-hybrid-search.md), [storage](../storage-agent.md),
   [MIME](../mime-agent.md), [search](../search.md), [build](../build-config-agent.md)
   and [RT-07](RT-07-embeddings.md) as historical background.
3. Inspect `MarkdownChunker`, `MailChunk`, `MailIndexReader`, `SearchControlSetTest`
   and the synthetic search fixtures. Inspect `ModelCatalog`, `OnnxEmbeddingModel`
   and model comparisons in `C:\git\lucene-rag-server` at `644ddad` read-only.

## Questions and evidence

- Try [USER2-small](https://huggingface.co/deepvk/USER2-small) first. Check the
  [candidate export](https://huggingface.co/Pood666/USER2-small/tree/main/onnx)
  against the upstream model. Matching source weights alone do not validate the graph.
  Compare [USER2-base](https://huggingface.co/deepvk/USER2-base) and other suitable
  long-context models. Use [multilingual-e5-small](https://huggingface.co/intfloat/multilingual-e5-small)
  as a baseline for speed and retrieval. Its 512-token window makes inclusion optional.
- Prioritize Russian retrieval, adequate context (prefer at least 8,192 tokens),
  modest CPU and memory use, reliable in-process Java inference and verifiable distribution.
  Include a heavier option only if its benefits justify it. Device selection is independent.
- For each proposed entry record an ID, a distinct human-readable vector version, upstream
  and export URLs, immutable revisions, license and redistribution conditions. List every
  required file with its relative path, byte count and SHA-256. Verify the tokenizer, prefixes,
  input names and types, special tokens, token limit, truncation, output shape, pooling,
  normalization and vector dimension against primary sources and actual outputs.
- Check Java compatibility with `com.microsoft.onnxruntime:onnxruntime_gpu:1.20.0` and
  `ai.djl.huggingface:tokenizers:0.40.0`. Verify CPU operation without CUDA and compare
  CUDA if available. Compare third-party exports with reference embeddings on identical
  inputs. Record tolerances, differences and any unverified platforms or exports.

## Measurements

Use synthetic mail only. Keep IT-33 chunk boundaries and IT-35 input formatting. Include
Russian paraphrases, short messages, long technical attachments, mixed-language terms
and tables. Put relevant information near both the start and end of long chunks.
Use identical queries, expected targets and distractors across models. Compare BM25,
vector-only and IT-35 hybrid ranking, including target ranks, top-1 and recall at 10.
Record truncation counts and misses attributable to truncation.

Report hardware, runtime, thread count, batch size, input lengths, model load time,
warm query latency, batch throughput and peak memory. Include short and long inputs
separately. Test practical CPU settings that leave capacity for other applications.
Compare the runtime default with automatic thread limits. Start with half the logical
processors available to the JVM, rounded down and clamped to 1–4 threads. Measure CPU
load and throughput and recommend a simple formula for IT-35.
Compare batch sizes for each proposed model on CPU and CUDA where available, including
batches of long inputs near the token limit. Recommend one batch size per model and
device for the catalog. Identify untested combinations and label estimates explicitly.
Separate published numbers from local measurements. Mark missing evidence “to verify”.

## Scope and deliverable

Research public sources and artifact metadata online. Run inference offline with explicitly
supplied local weights. No external inference, real mail, credentials, production archives or
automatic test downloads. Keep experimental code and artifacts outside tracked files.
Leave both projects' code, dependencies and test data unchanged.

Replace this brief at the same path with a dated English research report and update
the [research index](README.md). Include sources, a reproducible procedure, measured
results, candidate comparison, rejection reasons and a proposed catalog with one
recommended default. If weights are unavailable, list the exact missing checks and
artifacts without claiming verification. Do not start IT-35, commit or push.
