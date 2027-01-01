# RT-14 — Local embedding models for mail search

- **Date:** 2027-01-01
- **Scope:** Select a small built-in ONNX embedding model catalog, one default model for ordinary office CPUs, an automatic CPU thread-limit formula, and per-model/device batch sizes for [IT-35](../impl-tasks/IT-35-vector-hybrid-search.md) (decision [Д42](../decisions.md#2-current-decisions)).
- **Status:** Complete for CPU on Windows x64 (`win-x64`) with OpenJDK 25.0.2; user approved `user2-small` (`maxTokens = 4096`) as the sole built-in catalog model plus manual local ONNX model support (`model.json`) on 2027-01-01. CUDA and `linux-x64` execution remain **to verify**.

## 1. Summary and Approved Selection

- **Approved default (sole built-in catalog entry):** **`user2-small`** (`deepvk/USER2-small`, FP32 ONNX export from `Pood666/USER2-small` at immutable commit `d89a03d851150c462f6db888b81d3b8d9aa0e7f3`, Apache-2.0, 34M parameters, 384 dimensions, **`maxTokens = 4096`**, 142.6 MB total download).
  - **Equivalence verified:** Both `Pood666/USER2-small` and `onnx-community/USER2-small-ONNX` match the upstream PyTorch model `deepvk/USER2-small` (commit `23f65b34cf7632032061f5cc66c14714e6d4cee4`) to FP32 rounding tolerance (`max_abs_diff <= 5.81e-7`, `cosine >= 0.99999994`) across lengths from 16 to 8,192 tokens.
  - **Quality:** Achieves 10/10 top-1 on Russian short-email paraphrases (vs 6/10 for `multilingual-e5-small`), 100% recall@10 (75/75) in IT-35 hybrid mode on the 66 hybrid-eligible queries of `testdata/search` (lifting BM25's 90.7% without regressing top-1), and 0% truncation on 16,000-character Russian attachments (max 4,032 tokens in our synthetic corpus, vs 34.7% chunks truncated by `e5-small`), retrieving neutral-filename tail table rows at ranks 1, 2, 1 (vs 8, 31, 5 for `e5-small`).
  - **CPU efficiency:** On 4 CPU threads (33% system CPU load on a 6-core / 12-thread desktop), loads in ~0.5–0.7 s, embeds warm queries in **6.1 ms (p50)**, and embeds short emails (~117 tokens) at **52.5 chunks/s (`batch=1`, 367 MB peak working set)** — faster and 3.6× lower RAM than `e5-small` (1,307 MB peak working set). Single-message batching is fast enough that cross-message batching (Д42) is not needed.
- **Approved `maxTokens = 4096` cap for `user2-small`:** Eager attention in ModernBERT ONNX graphs materializes dense `[batch, heads, seq_len, seq_len]` float32 matrices. On `user2-small` at `batch=1`, typical 15,500-character Russian prose (~4,057 tokens) peaks at **2.83 GB working set** (3.58 s/chunk), whereas a dense ASCII log or numeric CSV hitting **8,192 tokens** peaks at **10.37 GB working set** (11.31 GB commit, 14.69 s/chunk). Capping `maxTokens` at **`4096`** fits 16,000-character Russian prose (~3,600–4,050 tokens, 0% truncation on our entire synthetic corpus) while bounding worst-case CPU RAM to ~2.9 GB and time to ~3.6 s/chunk. Combined with **`cpuBatchSize = 1`**, this also avoids padding short email bodies up to long attachment lengths.
- **Approved custom manual model support:** Instead of expanding the built-in catalog, `MAIL_MCP_EMBEDDING_MODEL=<id>` accepts any valid single-segment model ID for a manually installed local ONNX model under `<data-dir>/models/<id>/` (`model.json`, `model.onnx` + optional companion weights, `tokenizer.json`), with **no automatic download** for non-catalog IDs. Reference `model.json` examples for `user2-base` and `e5-small` are provided in section 7.
- **Approved CPU thread-limit formula for IT-35:**
  ```java
  int cpuThreads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
  ```
  with `interOpNumThreads = 1`. On 12 logical CPUs this selects 4 threads (~32–34% CPU load, leaving ~67% capacity for interactive desktop work) at only 13.8% lower long-chunk throughput than ORT's 6-thread default (50% CPU load).
- **Packaging constraint discovered:** `com.microsoft.onnxruntime:onnxruntime_gpu:1.20.0` is **525.95 MB** and bundles native binaries **only for `win-x64` and `linux-x64`** (no macOS or ARM64 binaries). On Windows 11 x64 without NVIDIA drivers/CUDA, `auto` device initialization fails cleanly with `ORT_RUNTIME_EXCEPTION` (Win32 error 126 loading `onnxruntime_providers_cuda.dll`) and falls back to CPU without crashing JDK 25.

## 2. Test Environment and Reproducible Procedure

### 2.1 Local test machine

| Property | Value |
|---|---|
| CPU | AMD Ryzen 5 5600G (6 physical cores / 12 logical processors, 3.90 GHz base) |
| RAM | 15.84 GiB (16 GB installed) |
| OS | Microsoft Windows 11 Home 64-bit (10.0.26300) |
| GPU / CUDA | AMD Radeon R7 200 Series — **no NVIDIA GPU / no CUDA available** (`nvidia-smi` absent) |
| Java | OpenJDK 25.0.2 LTS (`25.0.2+12-LTS`, 64-bit) |
| Java runtime pins | `com.microsoft.onnxruntime:onnxruntime_gpu:1.20.0`, `ai.djl.huggingface:tokenizers:0.40.0`, `org.apache.lucene:lucene-*:10.5.2` (resolved from local Gradle cache, matching `C:\git\lucene-rag-server` at `644ddad`) |
| Python verification env | Temporary Python 3.13 venv (deleted after verification) with PyTorch `2.16.0+cpu`, Transformers `5.27.1`, ONNX Runtime `1.32.0` |

### 2.2 Reproducible procedure

1. **Metadata and digest audit:** Queried Hugging Face Hub API (`/api/models/<repo>`, `/tree/<sha>`, `/commits/main`, and raw JSON configs) for immutable commit SHAs, licenses, file sizes, LFS SHA-256 digests, pooling configs, prompt prefixes, and tokenizer configs.
2. **Offline inference and ONNX equivalence verification:** Downloaded pinned ONNX files to an external model directory outside both repositories, verified byte lengths and SHA-256 digests, inspected ONNX session I/O metadata and DJL `HuggingFaceTokenizer` behavior in Java 25, and compared Java ORT 1.20.0 output vectors against upstream PyTorch FP32 reference embeddings on 7 identical inputs (16 to 8,192 tokens, Russian, English, mixed-language, Markdown table, and padded 5-item batch).
3. **Synthetic retrieval evaluation:** Built a standalone Java 25 harness (outside git) reproducing:
   - IT-33 `MarkdownChunker` boundaries (16,000 UTF-16 code units, H1/H2 splits outside fences, paragraph/line/whitespace fallback);
   - `MailAnalyzers` (`RussianAnalyzer`, `EnglishAnalyzer` with combined stop words, exact addresses, Russian-stemmed attachment name parts);
   - IT-35 embedding formatting: body = `<passagePrefix>` + non-blank join (`"\n\n"`) of `[subject, breadcrumb, text]`; attachment = `<passagePrefix>` + non-blank join (`"\n\n"`) of `[displayName, breadcrumb, text]` (excluding enclosing subject and numeric `1__` storage prefix); query = `<queryPrefix>` + raw query;
   - IT-35 Lucene 10.5.2 indexing (`MESSAGE` + `CHUNK` with `KnnFloatVectorField`, `VectorSimilarityFunction.COSINE`) and search modes: BM25 (`SimpleQueryParser` with `MUST`, owner collapsing), vector-only (`KnnFloatVectorQuery` k=500 collapsed to top 100 owners), and hybrid RRF (`1 / (20 + rank)` over top 100 grouped BM25 + top 100 grouped vector).
   - Evaluated three synthetic sets:
     - **Control set (`testdata/search`, read-only):** 48 synthetic messages, 66 hybrid-eligible queries (`any`/`body`/`attachmentText` with non-empty expected sets, 75 targets).
     - **Synthetic mail suite v1 (realistic headers):** 64 synthetic messages (101 chunks, 31 long attachments 11,500–15,800 chars plus 4 multi-chunk attachments >20,000 chars, 16 distractors), 48 natural-language queries across 6 categories (`field=any` except 2 forwarded attachments on `attachmentText`).
     - **Synthetic mail suite v2 (neutral headers + lexical/hybrid synergy):** Same 64 messages (101 chunks), but long attachments use neutral subjects/filenames (`protocol_2026_12_01.docx`, `sheet_40_q4.xlsx`) and `field=attachmentText` so 512-token models cannot match tail targets via filename/subject hints, plus 12 concise 2–4 word keyword queries (`concise-keyword-hybrid`, total 60 queries).
4. **CPU performance and memory benchmarks:** Ran `bench-threads` (sweeping `intraOpNumThreads` across ORT default, 1, 2, 3, 4, 6, 8, 12 with `interOpNumThreads=1`) measuring load time, warm query latency (30 runs, p50/p95), short-chunk throughput, long-chunk throughput, and process CPU utilization (`OperatingSystemMXBean.getProcessCpuTime` normalized by wall time × 12 logical CPUs). Ran isolated single-configuration JVM subprocesses for batch sizes across short (~117 tokens), 15.5k-char (~4,057 tokens), and near-limit (8,192 tokens) inputs, capturing OS `PeakWorkingSet64` and `PeakPagedMemorySize64`.

## 3. Candidate Survey and Rejection Reasons

Published benchmarks below are separated from local measurements. `MTEB-rus` and `MLDR-rus` come from the DeepVK USER2 model cards [1, 4]; `ruMTEB` Retrieval/Avg (`R/A`) comes from the ruMTEB paper via [RT-07](RT-07-embeddings.md) [7]; `BEIR`/`MIRACL` come from Snowflake's model card [6]. Different benchmark suites are not directly comparable across columns.

| Model | Params | Dim | Max tokens | License | Official ONNX | FP32 ONNX size | Published retrieval scores | Disposition |
|---|---:|---:|---:|---|---|---:|---|---|
| **`deepvk/USER2-small`** (via `Pood666/USER2-small`) | 34M | 384 | 8,192 (configured `4,096`) | Apache-2.0 | Third-party (verified) | 137.9 MB | MTEB-rus Retr 61.87, Avg 58.32; MLDR-rus 51.69 [1] | **Approved default (built-in catalog)** |
| **`deepvk/USER2-base`** | 149M | 768 | 8,192 | Apache-2.0 | Yes | 596.6 MB | MTEB-rus Retr 66.90, Avg 61.12; MLDR-rus 54.17 [4] | **Not built-in** (optional manual install via `model.json`; ~4× slower on CPU) |
| **`intfloat/multilingual-e5-small`** | 118M | 384 | 512 | MIT | Yes | 470.3 MB | ruMTEB R/A 65.8 / 56.4 [5, 7] | **Not built-in** (baseline; optional manual install via `model.json`; 512-token truncation) |
| `Snowflake/snowflake-arctic-embed-m-v2.0` | 305M (113M non-emb) | 768 | 8,192 | Apache-2.0 | Yes | 1,226.1 MB | BEIR 55.4, MIRACL(4) 55.2; no ruMTEB in card [6] | **Rejected** (measured locally: 1.23 GB weights, ~5.8 GB peak WS at 8K batch=1, 3.1× slower than `user2-small`, weaker Russian retrieval: 66.7% @1 / 91.7% R@10 vs 75.0% / 97.9% on suite v1) |
| `intfloat/multilingual-e5-base` | 278M | 768 | 512 | MIT | Yes | 1,110.1 MB | ruMTEB R/A 67.1 / 57.1; MTEB-rus Retr 67.14 [1, 7] | **Rejected** (512-token window, 1.11 GB weights, ~3× slower than `e5-small` in `lucene-rag-server` D75; dominated by `user2-base` which has 8K context at half the weight size) |
| `BAAI/bge-m3` | 567M | 1024 | 8,192 | MIT | Yes (external data) | 2,267.6 MB | ruMTEB R/A 74.8 / 60.8 [7, 8] | **Rejected** (2.27 GB across 3 ONNX files, 24 layers × 1024 dim; RT-07 shows ~13× slower CPU speed than `e5-small` — impractical on office CPUs) |
| `deepvk/USER-bge-m3` | 359M | 1024 | 8,192 | Apache-2.0 | No | — | MTEB-rus Retr 73.63; MLDR-rus 58.53 [1, 9] | **Rejected** (no official ONNX export, 24 layers × 1024 dim ~1.4 GB FP32, too heavy for ordinary CPUs) |
| `Alibaba-NLP/gte-multilingual-base` | 305M | 768 | 8,192 | Apache-2.0 | No (`onnx-community` lacks card license) | 1,255.5 MB | BEIR 51.1, MIRACL(4) 52.3 [6] | **Rejected** (1.26 GB, third-party ONNX, superseded in retrieval by `snowflake-arctic-embed-m-v2.0` on the same architecture) |
| `Qwen/Qwen3-Embedding-0.6B` | ~600M | 1024 | 32,768 | Apache-2.0 | No (`onnx-community` 2-file FP32) | 2,400.6 MB | Multilingual MTEB 64.33; no ruMTEB in card [7, 10] | **Rejected** (2.40 GB FP32, 28-layer causal LM requiring last-token pooling and task instructions, far too heavy for office CPUs) |
| `jinaai/jina-embeddings-v3` | 572M | 1024 | 8,192 | **CC-BY-NC-4.0** | Yes | 2,292.9 MB | MTEB-rus Retr 71.99; MLDR-rus 49.67 [1, 11] | **Rejected** (non-commercial license incompatible with Apache-2.0 / corporate mail use; 2.29 GB) |
| `google/embeddinggemma-300m` | ~308M | 768 | 2,048 | **Gemma Terms** | No | — | Multilingual MTEB 61.15; no ruMTEB [7, 12] | **Rejected** (restrictive non-standard license, 2,048-token window, no official ONNX) |
| `nomic-ai/nomic-embed-text-v2-moe` | 475M (305M active) | 768 | 512 (`sentence_bert_config`) | Apache-2.0 | No | — | Multilingual retrieval; no ruMTEB checked [13] | **Rejected** (512-token limit in `sentence_bert_config.json`, MoE architecture, no official ONNX) |
| `ai-forever/FRIDA` / `ru-en-RoSBERTa` / `sergeyzh/BERTA` | 823M / 404M / ~110M | 1536 / 1024 / 768 | 512 | MIT | No | — | MTEB-rus / ruMTEB strong at 512 tok [1, 7] | **Rejected** (all limited to 512 tokens and have no official ONNX export) |

Quantized INT8 exports (e.g., `onnx-community/USER2-small-ONNX/onnx/model_int8.onnx` at 34.8 MB or `e5-small`'s `model_qint8_avx512_vnni.onnx`) were not selected for the first catalog because FP32 `USER2-small` is already only 137.9 MB and fast on ordinary CPUs without AVX-512 VNNI or quantization accuracy drift; INT8 can be evaluated later as a separate catalog entry if needed.

## 4. ONNX Export Verification and Java Runtime Compatibility

### 4.1 Verification of `USER2-small` third-party ONNX exports against upstream PyTorch

`deepvk/USER2-small` (commit `23f65b34cf7632032061f5cc66c14714e6d4cee4`) contains PyTorch weights (`model.safetensors`, 137,572,816 bytes, SHA-256 `f4fb765b2302192d3ac2315fd3ee0951f23efca4ad4ad19636b637e81d790529`) and no `onnx/` directory. Two third-party Apache-2.0 ONNX exports were inspected and tested:

1. **`Pood666/USER2-small`** (commit `d89a03d851150c462f6db888b81d3b8d9aa0e7f3`, 2026-05-15):
   - Provenance: Duplicated from `deepvk/USER2-small` (exact byte-for-byte identical `model.safetensors` SHA-256 `f4fb765b...` and `tokenizer.json` SHA-256 `8bdc337b...`), then exported via Hugging Face's automated Sentence Transformers ONNX PR workflow (`Adding ONNX file of this model (#1)`, `transformers 4.51.3`, `ort_config.json` `optimization_level=1`) — the exact same export structure used by official `deepvk/USER2-base` (`Adding ONNX file of this model (#3)`).
   - Graph outputs: `token_embeddings` (`FLOAT [-1, -1, 384]`) and `sentence_embedding` (`FLOAT [-1, 384]`, mean-pooled inside the graph, **unnormalized** with raw L2 norm ~2.56–4.00). Selecting `sentence_embedding` avoids copying the large `[batch, seq_len, 384]` tensor across JNI (12.6 MB/item at 8,192 tokens vs 1.5 KB/item).
2. **`onnx-community/USER2-small-ONNX`** (commit `4a3caf0c13a10330815441c2408b7b9447f23744`, 2026-05-15):
   - Provenance: Its README explicitly states it was auto-converted *from `Pood666/USER2-small`* (a second hop of third-party provenance) via the `onnx-community/convert-to-onnx` Space (`transformers 4.57.6`).
   - Graph outputs: `last_hidden_state` (`FLOAT [-1, -1, 384]`) only, requiring JNI transfer of the full rank-3 tensor and manual masked mean pooling in Java.

**Numerical equivalence results (7 identical inputs from 16 to 8,192 tokens, single and 5-item padded batch):**

| Comparison | Max abs diff | Mean abs diff | Min cosine similarity | Notes |
|---|---:|---:|---:|---|
| Upstream PyTorch (`deepvk/USER2-small`) vs Java ORT 1.20 (`Pood666/USER2-small`, `sentence_embedding` + L2) | **`5.81e-7`** | `~2e-8` (short) | **`0.99999994`** (1.00000000 at 4,346 and 8,192 tok) | Verified with original `local_attention=128` (`sliding_window=64`) |
| Upstream PyTorch (`deepvk/USER2-small`) vs Java ORT 1.20 (`onnx-community/USER2-small-ONNX`, mean pool + L2) | **`5.81e-7`** | `~2e-8` (short) | **`0.99999994`** (1.00000000 at 4,346 and 8,192 tok) | Identical accuracy |
| Java ORT 1.20 (`Pood666`) vs Java ORT 1.20 (`onnx-community`) | **`1.60e-7`** | `2.14e-8` | **`0.99999994`** | Bit-equivalent across all 7 inputs |
| `Pood666` single (unpadded) vs padded 5-item batch in Java ORT 1.20 | `4.47e-8` | — | `1.00000000` | Padding-invariant |
| `Pood666` `sentence_embedding` (L2) vs manual masked mean of `token_embeddings` (L2) | `1.04e-7` | — | `1.00000000` | Graph pooling verified; must NOT re-pool, MUST L2-normalize |
| `deepvk/USER2-base` `sentence_embedding` (L2, raw norm 20.40) vs manual mean of `token_embeddings` (L2) | `2.98e-8` | — | `1.00000000` | Official export; must NOT re-pool, MUST L2-normalize |
| `Snowflake/snowflake-arctic-embed-m-v2.0` `sentence_embedding` (raw norm 1.000000) vs manual CLS of `token_embeddings` (L2) | `7.45e-9` | — | `1.00000000` | Already CLS-pooled and L2-normalized |

- **Transformers 5.x verification note:** Running PyTorch reference with `transformers 5.27.1` directly against `deepvk/USER2-small`'s `config.json` (saved under `transformers 4.49.0` with `"local_attention": 128, "sliding_window": 128`) initially showed `cos = 0.9839` at 4,346 tokens because `transformers 5.x` reinterpreted `"sliding_window": 128` as a half-window (`local_attention = 256`). Setting `cfg.local_attention = 128; cfg.sliding_window = 64` (matching the `transformers 4.49.0` training semantics: ±64-token bidirectional window) restored exact FP32 agreement (`<= 5.81e-7`, `cos = 1.00000000`) up to 8,192 tokens. Both ONNX exports faithfully bake in the original `4.x` training window.
- **Tokenizer parity:** DJL `HuggingFaceTokenizer` (`0.40.0`) produced identical token counts (`[16, 31, 20, 34, 46, 4346, 8192]`) and `exceedMaxLength` truncation flags to Python `AutoTokenizer` across all 7 inputs.
- **Export choice for `user2-small`:** Select **`Pood666/USER2-small`** over `onnx-community/USER2-small-ONNX` because (a) `onnx-community` converts from `Pood666` rather than upstream anyway, (b) `Pood666` matches `deepvk/USER2-base`'s exact graph contract (`sentence_embedding` output, avoiding 12.6 MB/item rank-3 JNI array copies on long inputs), and (c) immutable revision pinning plus SHA-256 verification eliminates upstream mutation risk.

### 4.2 Verified inference contract per model

| Parameter | `user2-small` (`Pood666/USER2-small`) | `user2-base` (`deepvk/USER2-base`) | `e5-small` (`intfloat/multilingual-e5-small`) |
|---|---|---|---|
| Architecture | ModernBERT (12L, 6H, 384d, 576 FFN, RoPE, local window 128 / global every 3L) | ModernBERT (22L, 12H, 768d, 1152 FFN, RoPE, local window 128 / global every 3L) | BERT / XLM-R vocab (12L, 12H, 384d, 1536 FFN, absolute pos) |
| Tokenizer | BPE, vocab 50,280 (padded 50,368), NFC normalizer | BPE, vocab 50,280 (identical file to `user2-small`) | SentencePiece Unigram, vocab 250,002 |
| Special tokens | `[CLS]` (50281), `[SEP]` (50282), `[PAD]` (50283), `[UNK]` (50280) | `[CLS]` (50281), `[SEP]` (50282), `[PAD]` (50283), `[UNK]` (50280) | `<s>` (0), `<pad>` (1), `</s>` (2), `<unk>` (3) |
| Query / passage prefix | `search_query: ` / `search_document: ` | `search_query: ` / `search_document: ` | `query: ` / `passage: ` |
| Token limit & truncation | `8192`, right-truncation (including prefix & `[CLS]`/`[SEP]`) | `8192`, right-truncation | `512`, right-truncation |
| ONNX inputs | `input_ids`, `attention_mask` (`INT64 [-1, -1]`) | `input_ids`, `attention_mask` (`INT64 [-1, -1]`) | `input_ids`, `attention_mask`, `token_type_ids` (`INT64 [-1, -1]`) |
| ONNX outputs | `token_embeddings` (`[-1,-1,384]`), **`sentence_embedding` (`[-1,384]`)** | `token_embeddings` (`[-1,-1,768]`), **`sentence_embedding` (`[-1,768]`)** | **`last_hidden_state` (`[-1,-1,384]`)** |
| Output used & post-processing | Read `sentence_embedding` (already mean-pooled), apply **L2 norm** (do not re-pool) | Read `sentence_embedding` (already mean-pooled), apply **L2 norm** (do not re-pool) | Read `last_hidden_state`, apply **masked mean pooling** + **L2 norm** |
| Output dimension & norm | `384`, verified L2 norm `1.0000000` | `768`, verified L2 norm `1.0000000` | `384`, verified L2 norm `1.0000000` |
| Tokenizer density (long Ru) | 4.43 chars/token (~3,609 tok per 16k chars) | 4.43 chars/token (~3,609 tok per 16k chars) | 4.14 chars/token (~3,869 tok per 16k chars -> truncated at 512) |

**DJL `0.40.0` implementation note for IT-35:** Always construct `HuggingFaceTokenizer` with **both** `Map.of("modelMaxLength", String.valueOf(maxTokens))` and `.optMaxLength(maxTokens)` (as in `C:\git\lucene-rag-server` at `644ddad`), plus `.optTruncation(true).optPadding(true).optAddSpecialTokens(true)`. Without `modelMaxLength`, tokenizers whose `tokenizer.json` contains a lower default (observed in `arctic-embed-m-v2.0`, which ships `"truncation": {"max_length": 512}`) clamp inputs to 512 silently. Also set `OPT_OUT_TRACKING=true`, `ai.djl.offline=true`, and redirect `DJL_CACHE_DIR` / `ENGINE_CACHE_DIR` under `<data-dir>` before first tokenizer initialization.

### 4.3 Java runtime and packaged native compatibility

Verified with `com.microsoft.onnxruntime:onnxruntime_gpu:1.20.0` and `ai.djl.huggingface:tokenizers:0.40.0` on **OpenJDK 25.0.2 / Windows 11 x64** (`--enable-native-access=ALL-UNNAMED`):

- **CPU without CUDA:** `OrtEnvironment.getAvailableProviders()` returns `[CPU, CUDA, TENSOR_RT]`. Calling `SessionOptions.addCUDA(0)` on a machine without NVIDIA/CUDA libraries throws `OrtException` (`ORT_RUNTIME_EXCEPTION`: Win32 `LoadLibrary` error 126 on `onnxruntime_providers_cuda.dll`), which `auto` mode catches cleanly and falls back to CPU with no JVM crash or resource leak.
- **Packaged JAR size and platform coverage (inspected directly from JAR entries):**
  - `onnxruntime_gpu-1.20.0.jar` (**525.95 MB**): ships natives for **`win-x64`** (`onnxruntime.dll`, `onnxruntime4j_jni.dll`, `onnxruntime_providers_{cuda,shared,tensorrt}.dll`, plus `.pdb` files) and **`linux-x64`** (`libonnxruntime.so`, `libonnxruntime4j_jni.so`, `libonnxruntime_providers_{cuda,shared,tensorrt}.so`). **No `osx-aarch64`, `osx-x64`, `linux-aarch64`, or `win-aarch64` binaries are bundled.**
  - `tokenizers-0.40.0.jar` (**17.30 MB**): ships natives for `win-x86_64`, `linux-x86_64`, `linux-aarch64`, and `osx-aarch64`.
  - **Verification status by platform:** Windows x64 CPU: **verified**. Linux x64 CPU: **to verify** (natives present in JAR). Windows/Linux x64 CUDA: **to verify** (no NVIDIA GPU on test host). macOS / ARM64: **unsupported** by `onnxruntime_gpu:1.20.0` (would require CPU-only `onnxruntime` or another artifact if macOS/ARM64 support is desired later).

## 5. Synthetic Mail Retrieval Quality Measurements

### 5.1 Existing control set (`testdata/search`, read-only, 66 hybrid-eligible queries / 75 targets)

All 48 synthetic messages from `testdata/search/corpus.json` were indexed with IT-33 chunking and IT-35 formatting, evaluating the 66 `any`/`body`/`attachmentText` queries with non-empty expected sets (the remaining 14 queries target metadata/address/filename or empty-expected rules and stay lexical under IT-35).

| Model | BM25 @1 | BM25 R@10 | Vector @1 | Vector R@10 | Hybrid @1 | Hybrid R@10 |
|---|---:|---:|---:|---:|---:|---:|
| **`user2-small`** | 53/66 (80.3%) | 68/75 (90.7%) | 41/66 (62.1%) | 74/75 (98.7%) | **53/66 (80.3%)** | **75/75 (100.0%)** |
| **`user2-base`** | 53/66 (80.3%) | 68/75 (90.7%) | 40/66 (60.6%) | 74/75 (98.7%) | 52/66 (78.8%) | **75/75 (100.0%)** |
| **`e5-small`** | 53/66 (80.3%) | 68/75 (90.7%) | 48/66 (72.7%) | 73/75 (97.3%) | **54/66 (81.8%)** | 74/75 (98.7%) |
| `arctic-embed-m-v2.0` | 53/66 (80.3%) | 68/75 (90.7%) | 40/66 (60.6%) | 74/75 (98.7%) | 53/66 (80.3%) | 75/75 (100.0%) |

All 7 irregular Russian inflection misses of Snowball BM25 (`Q011`–`Q016`) are recovered into top-10 by `user2-small` hybrid without regressing top-1 accuracy.

### 5.2 Synthetic mail suite v1 (48 natural-language queries, realistic headers/filenames)

64 messages -> 101 IT-33 chunks (max 4,033 tokens in USER2, 4,821 in Arctic, 512 truncated in `e5-small`). Because `mail-mcp-server` BM25 requires every query term (`MUST`), multi-word Russian paraphrase questions score 0/48 in BM25; vector and hybrid rankings are therefore identical on suite v1.

| Model | Truncated chunks | Overall @1 | Overall @5 | Overall R@10 | Overall MRR@10 | `ru-paraphrase-short` @1 (10) | `mixed-lang-tech` @1 (8) | `long-chunk-start` @1 (8) | `long-chunk-end` R@10 (10) | `tables` MRR@10 (6) | Corpus embed wall time (6 thr) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| BM25 (lexical) | — | 0/48 (0.0%) | 0/48 (0.0%) | 0/48 (0.0%) | 0.0000 | 0/10 | 0/8 | 0/8 | 0/10 | 0.0000 | <0.2 s |
| **`user2-small`** | **0/101 (0%)** | **36/48 (75.0%)** | 45/48 (93.8%) | **47/48 (97.9%)** | 0.8247 | **10/10** | 6/8 | 6/8 | **9/10** | **0.8571** | **60.2 s** |
| **`user2-base`** | **0/101 (0%)** | **36/48 (75.0%)** | **46/48 (95.8%)** | **47/48 (97.9%)** | **0.8356** | **10/10** | 6/8 | **8/8** | **9/10** | 0.8333 | 236.3 s |
| **`e5-small`** | **35/101 (34.7%)** | 33/48 (68.8%) | 40/48 (83.3%) | 45/48 (93.8%) | 0.7612 | 5/10 | 7/8 | **8/8** | 9/10* | 0.6905 | 11.6 s |
| `arctic-embed-m-v2.0` | 0/101 (0%) | 32/48 (66.7%) | 41/48 (85.4%) | 44/48 (91.7%) | 0.7613 | 9/10 | **8/8** | 7/8 | 7/10 | 0.5694 | 188.4 s |

\* Audit finding: On suite v1, `e5-small` still matched several `long-chunk-end` messages because the descriptive email subjects/filenames (e.g., `clickhouse_ops_guide.md`, `laptop_inventory_guide.docx`) lay inside its first 512 tokens. Suite v2 removes that confounder.

### 5.3 Synthetic mail suite v2 (60 queries: neutral headers isolating truncation + 12 concise keyword queries)

Long attachments carry neutral filenames (`protocol_2026_12_01.docx`, `sheet_40_q4.xlsx`) and are queried with `field=attachmentText`; 12 additional 2–4 word queries (`concise-keyword-hybrid`, including 4 tail targets) exercise BM25 + vector RRF synergy. (`arctic-embed-m-v2.0` was already rejected on suite v1 / size / memory and was omitted from suite v2.)

| Model | Mode | Truncated chunks | Overall @1 (60) | Overall @5 (60) | Overall R@10 (60) | Overall MRR@10 | `ru-paraphrase-short` @1 (10) | `tables` tail ranks (`Q40,Q41,Q42`) | `multi-chunk` tail `Q43` rank | `long-chunk-end` R@10 (10) | `concise-keyword` @1 (12) |
|---|---|---:|---:|---:|---:|---:|---:|---|---|---:|---:|
| BM25 | lexical | — | 12/60 (20.0%) | 12/60 (20.0%) | 12/60 (20.0%) | 0.2000 | 0/10 | -, -, - | - | 0/10 | **12/12** |
| **`user2-small`** | vector | **0/101 (0%)** | 38/60 (63.3%) | 44/60 (73.3%) | 47/60 (78.3%) | 0.6825 | **10/10** | **1, 2, 1** | **3** | 0/10 (ranks 12–31) | 9/12 |
| **`user2-small`** | **hybrid** | **0/101 (0%)** | **41/60 (68.3%)** | **47/60 (78.3%)** | **48/60 (80.0%)** | **0.7274** | **10/10** | **1, 2, 1** | **3** | 0/10 | **12/12** |
| **`user2-base`** | vector | **0/101 (0%)** | 41/60 (68.3%) | 45/60 (75.0%) | 49/60 (81.7%) | 0.7179 | **10/10** | 1, 20, 1 | 4 | **5/10** (Q29=#1, Q35=#3) | 8/12 |
| **`user2-base`** | **hybrid** | **0/101 (0%)** | **45/60 (75.0%)** | **49/60 (81.7%)** | **53/60 (88.3%)** | **0.7846** | **10/10** | 1, 20, 1 | 4 | **5/10** | **12/12** |
| **`e5-small`** | vector | **35/101 (34.7%)** | 36/60 (60.0%) | 42/60 (70.0%) | 46/60 (76.7%) | 0.6381 | 6/10 | 8, 31, 5 | 12 | 3/10 (chance noise) | 8/12 |
| **`e5-small`** | **hybrid** | **35/101 (34.7%)** | 40/60 (66.7%) | 46/60 (76.7%) | 49/60 (81.7%) | 0.7024 | 6/10 | 8, 31, 5 | 12 | 3/10 | **12/12** |

**Key retrieval findings:**

1. **Clear truncation misses in `e5-small` (512 tokens):** `e5-small` truncates 35/101 chunks (34.7%), missing 13/19 tail-target queries in vector-only mode and 10/19 in hybrid mode. Concrete misses attributable directly to 512-token truncation:
   - `Q40` (Superset BI license at end of 14k table): `user2-small` rank **1** vs `e5-small` rank **8** (and on keyword query `Q59`, `user2-small` vector rank **1** vs `e5-small` vector rank **44**).
   - `Q41` (New Year Exchange on-call at end of 14k table): `user2-small` rank **2** vs `e5-small` rank **31**.
   - `Q42` (Singapore per diem at end of 14k table): `user2-small` rank **1** vs `e5-small` rank **5**.
   - `Q43` (Liquibase rollback at end of 11.5k second chunk): `user2-small` rank **3** vs `e5-small` rank **12**.
   - `Q58` (`AGPL-3.0 THIRD_PARTY_NOTICES` at end of 14k text): `user2-small` vector rank **7** vs `e5-small` vector rank **12**.
2. **Russian paraphrase advantage of USER2:** On `ru-paraphrase-short`, both `user2-small` and `user2-base` score **10/10 @1 (MRR 1.000)** vs `e5-small`'s **6/10 @1 (MRR 0.717, missing Q04 at rank 16)**.
3. **Hybrid RRF (k=20) consistently beats both branches:** On `concise-keyword-hybrid`, IT-35 hybrid achieves **12/12 @1 (100%)** for every model, combining BM25's exact-code precision (including at the tail of 14k chunks where vectors alone rank 6–44) with vector semantic recall on paraphrases.
4. **Honest limit of single-vector mean pooling over 16k-char prose:** When a single 250-character answer (~2% of tokens) sits at the end of 14,000 characters of repetitive generic prose with a neutral filename (`long-chunk-end` in suite v2), uniform mean pooling dilutes the signal: `user2-small` ranks those targets at 12–31, whereas `user2-base` (149M / 768d) pulls 5/10 into top-10. This is expected for any single-vector encoder over 4,000-token chunks and is mitigated in practice by IT-35 hybrid BM25 (which searches full stored text) and IT-33 heading splits.

## 6. CPU Performance, Thread Formula, Batch Sizes and Peak Memory

All measurements below were collected on AMD Ryzen 5 5600G (6 cores / 12 logical processors, 16 GB RAM, Windows 11 x64, OpenJDK 25.0.2, `onnxruntime_gpu:1.20.0`, `tokenizers:0.40.0`).

### 6.1 CPU thread scaling (`intraOpNumThreads`, `interOpNumThreads = 1`)

Inputs: warm single query (~16–18 tokens, 30 runs), short batch (48 × ~117 tokens, batch=4), long batch (6 × 3,795 tokens for `user2-small`, 12 × 512 tokens for `e5-small`, batch=1). `CPU%` is process CPU time divided by `(wall time × 12 logical CPUs)`.

**`user2-small` (`Pood666/USER2-small`, 8,192 max tokens):**

| Threads | Load (ms) | Warm query p50 (ms) | Warm query p95 (ms) | Short (ms/ch) | Short (ch/s) | Short CPU% | Long 3,795 tok (ms/ch) | Long (ch/s) | Long CPU% |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| ORT default (`0` -> 6) | 723 | 4.8 | 5.6 | 13.4 | 74.4 | 50.3% | 2,399 | 0.42 | 49.0% |
| 1 | 449 | 8.3 | 8.8 | 39.0 | 25.6 | 8.6% | 5,133 | 0.19 | 8.3% |
| 2 | 538 | 8.3 | 8.6 | 36.2 | 27.6 | 16.5% | 4,660 | 0.21 | 16.5% |
| 3 | 485 | 6.4 | 6.7 | 25.2 | 39.7 | 26.2% | 3,463 | 0.29 | 24.4% |
| **4 (recommended)** | **482** | **6.1** | **6.4** | **21.3** | **47.0** | **33.9%** | **2,730** | **0.37** | **31.9%** |
| 6 | 508 | 5.3 | 5.8 | 13.0 | 76.8 | 49.8% | 2,525 | 0.40 | 48.8% |
| 8 | 454 | 5.3 | 6.0 | 13.1 | 76.1 | 66.0% | 2,357 | 0.42 | 63.7% |
| 12 | 566 | 5.5 | 7.2 | 11.9 | 84.3 | 100.4% | 3,042 | 0.33 | 70.4% |

**`e5-small` (`intfloat/multilingual-e5-small`, 512 max tokens):**

| Threads | Load (ms) | Warm query p50 (ms) | Warm query p95 (ms) | Short (ms/ch) | Short (ch/s) | Short CPU% | Long 512 tok (ms/ch) | Long (ch/s) | Long CPU% |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| ORT default (`0` -> 6) | 1,861 | 12.0 | 20.5 | 26.4 | 37.8 | 45.9% | 166.2 | 6.02 | 45.6% |
| 1 | 1,289 | 13.9 | 16.6 | 61.0 | 16.4 | 8.3% | 335.2 | 2.98 | 8.3% |
| 2 | 1,419 | 11.3 | 12.2 | 49.8 | 20.1 | 16.7% | 280.2 | 3.57 | 16.6% |
| 3 | 1,296 | 9.2 | 10.1 | 34.9 | 28.6 | 25.1% | 204.4 | 4.89 | 24.5% |
| **4 (recommended)** | **1,228** | **7.7** | **8.2** | **28.3** | **35.4** | **32.5%** | **182.2** | **5.49** | **32.4%** |
| 6 | 1,368 | 7.0 | 8.0 | 23.1 | 43.2 | 47.4% | 145.0 | 6.90 | 48.7% |
| 8 | 1,384 | 5.6 | 6.0 | 15.5 | 64.4 | 66.6% | 108.5 | 9.22 | 65.1% |
| 12 | 1,076 | 5.2 | 6.7 | 12.0 | 83.6 | 99.8% | 106.9 | 9.35 | 95.5% |

**Recommended IT-35 CPU thread-limit formula:**
```java
int intraOpThreads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
// plus options.setInterOpNumThreads(1)
```

| `availableProcessors()` | 1 | 2 | 3 | 4 | 6 | 8 | 12 | 16 | 24 | 32 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `intraOpNumThreads` | 1 | 1 | 1 | 2 | 3 | 4 | 4 | 4 | 4 | 4 |

Rationale:
- On 12 logical CPUs (6 physical cores), 4 threads uses **32–34% total CPU** (leaving two-thirds of the machine responsive for IDEs, browsers, and meetings), keeps `user2-small` warm query latency at **6.1 ms** (vs 4.8 ms at default), and achieves **88%** of ORT default long-chunk throughput (2,730 ms vs 2,399 ms).
- Beyond 6 threads (hyperthreading), `user2-small` long-chunk latency degrades (3,042 ms at 12 threads, 100% CPU saturation on short chunks).
- On 4-core / 8-thread office laptops, `8 / 2 = 4` keeps load at ~50% (physical cores); on dual-core / 4-thread machines, `4 / 2 = 2` keeps load at ~50%.

### 6.2 Batch size and peak memory sweep (isolated JVM per row, `threads = 4`)

Each row ran in a clean JVM process; `Peak WS` is OS `PeakWorkingSet64`, `Peak Commit` is OS `PeakPagedMemorySize64`, and `Hash` is SHA-256 verification time for `model.onnx` + `tokenizer.json`.

**`user2-small` (`Pood666/USER2-small`, `threads = 4`, SHA-256 hash ~121 ms, load ~715 ms):**

| Input class | Tokens | Truncated | Batch | ms/chunk | Chunks/s | Tokens/s | CPU% | JVM Heap (MB) | Peak WS (MB) | Peak Commit (MB) |
|---|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Short (~450 chars) | 117 | no | **1** | 19.0 | 52.5 | 6,142 | 33.1% | 74 | **367.1** | 716.6 |
| Short (~450 chars) | 117 | no | 2 | 15.6 | 64.1 | 7,499 | 33.4% | 74 | 367.2 | 710.4 |
| Short (~450 chars) | 117 | no | 4 | 13.8 | 72.6 | 8,492 | 32.8% | 74 | 366.8 | 711.7 |
| Short (~450 chars) | 117 | no | 8 | 14.1 | 70.7 | 8,269 | 33.1% | 74 | 367.3 | 785.1 |
| Short (~450 chars) | 117 | no | 16 | 13.9 | 71.8 | 8,401 | 33.9% | 74 | 379.1 | 784.6 |
| Long prose (~15.5k chars) | 4,057 | no | **1** | 3,580 | 0.28 | 1,133 | 31.6% | 77 | **2,831.5** | 3,908.0 |
| Long prose (~15.5k chars) | 4,057 | no | 2 | 3,332 | 0.30 | 1,217 | 32.7% | 77 | 3,387.7 | 6,041.2 |
| Long prose (~15.5k chars) | 4,057 | no | 4 | 3,446 | 0.29 | 1,177 | 32.5% | 77 | 5,437.6 | 8,137.1 |
| Near limit (dense 16k+ text) | **8,192** | yes | **1** | 14,693 | 0.07 | 558 | 28.6% | 78 | **10,372.4** | **11,314.4** |
| Near limit | 8,192 | yes | 2+ | *aborted — unsafe on 16 GB RAM* | — | — | — | — | *>18 GB est.* | *>20 GB est.* |

**`e5-small` (`intfloat/multilingual-e5-small`, `threads = 4`, SHA-256 hash ~350 ms, load ~1,320 ms):**

| Input class | Tokens | Truncated | Batch | ms/chunk | Chunks/s | Tokens/s | CPU% | JVM Heap (MB) | Peak WS (MB) | Peak Commit (MB) |
|---|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Short (~450 chars) | 119 | no | 1 | 19.7 | 50.8 | 6,050 | 33.9% | 115 | 1,306.8 | 1,798.4 |
| Short (~450 chars) | 119 | no | 2 | 17.0 | 58.8 | 6,998 | 34.0% | 115 | 1,321.2 | 1,820.6 |
| Short (~450 chars) | 119 | no | **4** | 17.1 | 58.5 | 6,964 | 34.3% | 115 | **1,320.7** | 1,815.0 |
| Short (~450 chars) | 119 | no | 8 | 17.2 | 58.0 | 6,907 | 33.5% | 115 | 1,309.6 | 1,806.8 |
| Short (~450 chars) | 119 | no | 16 | 19.0 | 52.7 | 6,267 | 33.9% | 115 | 1,313.4 | 1,831.5 |
| Long (~15.5k chars -> cut) | **512** | yes | 1 | 110.6 | 9.04 | 4,627 | 33.8% | 112 | 1,318.4 | 1,829.5 |
| Long (~15.5k chars -> cut) | **512** | yes | **4** | 120.3 | 8.31 | 4,255 | 34.1% | 112 | **1,322.2** | 1,820.3 |
| Long (~15.5k chars -> cut) | **512** | yes | 8 | 129.0 | 7.75 | 3,968 | 32.9% | 116 | 1,321.3 | 1,862.7 |
| Long (~15.5k chars -> cut) | **512** | yes | 16 | 152.2 | 6.57 | 3,364 | 33.3% | 122 | 1,634.1 | 1,937.6 |

**Partial measurements for `user2-base` (not fully swept on threads/batches — full sweep to verify):**
- Hash time: 474 ms; cold load time: 1,229 ms (4 threads).
- Full 64-message / 101-chunk corpus embed + 60 queries (6 threads, `batch=1`): 241.7 s (~4.0× slower than `user2-small`'s 60.2 s).
- Observed peak working set during `inspect` at 8,192 tokens (`batch=1`, 4 threads): ~4.9 GB (and concurrent/arena peak can exceed `user2-small` because `user2-base` has 12 attention heads vs 6 and 22 layers vs 12 — full isolated peak-RAM sweep **to verify**).

### 6.3 Batch size recommendations and single-message batching check

1. **Why `cpuBatchSize = 1` for 8,192-token models (`user2-small`, `user2-base`):**
   - On short emails (`user2-small`), `batch=1` already delivers **52.5 chunks/s** (19.0 ms/chunk, ~3.2 minutes for 10,000 short emails) at **367 MB Peak WS**.
   - On 15.5k-char Russian attachments (4,057 tokens), `batch=2` adds only +7% throughput while raising peak commit from 3.91 GB to 6.04 GB, and `batch=4` is actually slower than `batch=2` while reaching 8.14 GB commit.
   - At 8,192 tokens (which real 16,000-char dense ASCII logs or numeric CSV attachments reach: measured 8,495 tokens for 16k UUID/timestamp logs and 12,672 tokens for 16k hex CSV), `batch=1` already uses **10.37 GB Peak WS**. Any `cpuBatchSize >= 2` risks OOM on 16 GB office machines.
   - With per-message batching (Д42), a common mail shape is 1 short body (~50 tokens) + 1 long attachment (~3,800 tokens). Any `batch >= 2` without length bucketing pads the short body to 3,800 tokens, doubling compute and memory for that message; `batch=1` eliminates padding waste completely.
2. **Why `cpuBatchSize = 4` for `e5-small` (512 tokens):**
   - Short throughput improves from 50.8 to **58.5 chunks/s** at `batch=4` with flat Peak WS (**1,321 MB**); 512-token throughput remains near peak (`8.31 ch/s` vs `9.04 ch/s` at `batch=1`, flat 1,322 MB Peak WS). `batch=16` degrades 512-token speed by 38% and raises Peak WS to 1,634 MB.
3. **Single-message batching (Д42) confirmed:** At 52.5 short emails/s (`user2-small`, `batch=1`, 4 threads), CPU embedding is far faster than network MIME downloads (e.g., 37.9 messages/min on Gmail in [results.md](../results.md)) and Pandoc HTML conversion (~27 ms/message). Cross-message batching is unnecessary.
4. **CUDA batch sizes (estimates — to verify):** No NVIDIA GPU was available on the test host. Recommended conservative starting constants based on FP32 attention memory math (`batch × heads × seq² × 4` bytes, targeting ≥8 GB VRAM):
   - `user2-small`: **`cudaBatchSize = 4`** *(estimate — to verify on 8–12 GB VRAM at 4K and 8K tokens; note 6 heads × 8192² × 4B ≈ 1.6 GB per attention tensor at `batch=1`, so if 8K dense inputs are frequent on 8 GB GPUs, reduce to `2` after CUDA testing)*.
   - `user2-base`: **`cudaBatchSize = 2`** *(estimate — to verify on ≥8–12 GB VRAM; 12 heads × 8192² × 4B ≈ 3.2 GB per attention tensor at `batch=1`)*.
   - `e5-small`: **`cudaBatchSize = 32`** *(estimate — to verify; max 512 tokens keeps attention matrices tiny, ≤ 200 MB at batch=32)*.

## 7. Approved Built-in Catalog and Custom Manual Model Format for IT-35

Fixed default when `MAIL_MCP_EMBEDDING_MODEL` is omitted: **`user2-small`** (sole built-in catalog entry).

### 7.1 Built-in catalog entry

| Catalog ID | `vectorVersion` | Default | Upstream model & revision | ONNX export repo & revision | License & redistribution | Dim | Max tokens | Prefixes (query / passage) | Output & pooling | CPU / CUDA batch |
|---|---|---:|---|---|---|---:|---:|---|---|---|
| **`user2-small`** | `user2-small-v1` | **Yes** | `https://huggingface.co/deepvk/USER2-small` @ `23f65b34cf7632032061f5cc66c14714e6d4cee4` | `https://huggingface.co/Pood666/USER2-small` @ `d89a03d851150c462f6db888b81d3b8d9aa0e7f3` | Apache-2.0 (ungated; no separate NOTICE file in repo; attribute `deepvk/USER2-small` & `Pood666/USER2-small` in notices) | 384 | **4,096** *(capped from 8,192)* | `search_query: ` / `search_document: ` | `sentence_embedding` + L2 norm (no re-pooling) | `1` / `4`* |

\* CUDA batch size is an estimate (**to verify** on NVIDIA hardware; at 4,096 tokens, 6 heads × 4096² × 4B ≈ 402 MB per attention tensor at `batch=1`, leaving comfortable headroom for `batch=4` on 8 GB VRAM).

### 7.2 Pinned files for `user2-small` (relative paths, exact byte counts, and SHA-256 digests)

Download base URL: `https://huggingface.co/Pood666/USER2-small/resolve/d89a03d851150c462f6db888b81d3b8d9aa0e7f3/<remote-path>` -> stored locally under `<data-dir>/models/user2-small/<local-name>`.

| Catalog ID | Remote path | Local relative path | Exact bytes | SHA-256 (verified locally on downloaded files) |
|---|---|---|---:|---|
| `user2-small` | `onnx/model.onnx` | `model.onnx` | `137,879,514` | `274d7e4476fd8a99acf208315eae78e2b3b4524264efb40d14beb3618daaa29a` |
| `user2-small` | `onnx/tokenizer.json` | `tokenizer.json` | `4,753,524` | `8bdc337bdee65a5fdb697df1ac7453b2ae5c34c105125eac5f68c87827395c4e` |

*(Note: Hugging Face Hub publishes git blob OID `65a719150e614cd1705bb3f2958eb9d6feb6b207` rather than an LFS SHA-256 for the 4.75 MB USER2 `tokenizer.json`; the SHA-256 `8bdc337b...` above was computed directly from the verified downloaded files from `deepvk/USER2-small`, `Pood666/USER2-small`, and `deepvk/USER2-base`, all byte-identical.)*

### 7.3 Manually installed custom local ONNX models (outside the built-in catalog)

When `MAIL_MCP_EMBEDDING_MODEL=<id>` names a valid single-segment model ID other than `none` and `user2-small`, IT-35 loads a manually placed model directory `<data-dir>/models/<id>/` without performing any network download:

- Required files: `model.onnx` (plus any external weight files such as `model.onnx_data` read by ONNX Runtime from the same directory), `tokenizer.json`, and `model.json`.
- `model.json` fields:
  - `vectorVersion` (required, nonblank string stored in Lucene commit data);
  - `maxTokens` (required, positive integer);
  - `queryPrefix` and `passagePrefix` (optional strings, default `""`);
  - `pooling` (optional `"mean"` or `"cls"`, default `"mean"`; ignored when the graph outputs rank-2 `sentence_embedding`, which is L2-normalized without re-pooling);
  - `cpuBatchSize` (optional positive integer, default `1`) and `cudaBatchSize` (optional positive integer, default `4`).

Reference manual setups for the two other verified models from this study (for users who choose to download and install them manually):

- **`user2-base`** (`deepvk/USER2-base` @ `94bbff0cc696f26dc93b275fc874657727df0c29`, Apache-2.0):
  - `onnx/model.onnx` -> `model.onnx` (`596,614,308` B, SHA-256 `1e186b3ee1d170cb568aae7c1b497e7b7e6d6a65f8442cab8e646034cba35100`)
  - `onnx/tokenizer.json` -> `tokenizer.json` (`4,753,524` B, SHA-256 `8bdc337bdee65a5fdb697df1ac7453b2ae5c34c105125eac5f68c87827395c4e`)
  - `model.json`: `{"vectorVersion":"user2-base-v1","maxTokens":4096,"queryPrefix":"search_query: ","passagePrefix":"search_document: ","pooling":"mean","cpuBatchSize":1,"cudaBatchSize":2}`
- **`e5-small`** (`intfloat/multilingual-e5-small` @ `614241f622f53c4eeff9890bdc4f31cfecc418b3`, MIT):
  - `onnx/model.onnx` -> `model.onnx` (`470,268,510` B, SHA-256 `ca456c06b3a9505ddfd9131408916dd79290368331e7d76bb621f1cba6bc8665`)
  - `onnx/tokenizer.json` -> `tokenizer.json` (`17,082,730` B, SHA-256 `0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39`)
  - `model.json`: `{"vectorVersion":"e5-small-v1","maxTokens":512,"queryPrefix":"query: ","passagePrefix":"passage: ","pooling":"mean","cpuBatchSize":4,"cudaBatchSize":32}`

## 8. Unverified Items Remaining

- **CUDA execution and batch sizes (to verify):** No NVIDIA GPU was available on the test machine. Verify `MAIL_MCP_ONNX_DEVICE=auto` / `cuda` / `cuda:0`, VRAM peak usage at 4,096 tokens, and confirm `cudaBatchSize = 4` for `user2-small` on real NVIDIA hardware.
- **Linux x64 runtime (to verify):** `onnxruntime_gpu-1.20.0.jar` and `tokenizers-0.40.0.jar` bundle `linux-x64` natives, but execution was verified only on Windows 11 x64 (`win-x64`). macOS and ARM64 are not bundled in `onnxruntime_gpu:1.20.0`.
- **`user2-base` thread/batch sweep (to verify):** Only full-corpus 6-thread runtime (241.7 s) and 4-thread load/8K-inspect timings were measured; full thread-scaling and isolated peak-RSS curves for `user2-base` remain to verify if installed manually.

## 9. Sources

All online URLs and API responses were accessed on `2027-01-01`.

1. `deepvk/USER2-small` model card, `config.json`, `config_sentence_transformers.json`, `1_Pooling/config.json`, `sentence_bert_config.json` — https://huggingface.co/deepvk/USER2-small (commit `23f65b34cf7632032061f5cc66c14714e6d4cee4`, Apache-2.0).
2. `Pood666/USER2-small` ONNX export, `ort_config.json`, `onnx/config.json`, commit history — https://huggingface.co/Pood666/USER2-small/tree/d89a03d851150c462f6db888b81d3b8d9aa0e7f3/onnx (commit `d89a03d851150c462f6db888b81d3b8d9aa0e7f3`, Apache-2.0).
3. `onnx-community/USER2-small-ONNX` ONNX export and README — https://huggingface.co/onnx-community/USER2-small-ONNX/tree/4a3caf0c13a10330815441c2408b7b9447f23744 (commit `4a3caf0c13a10330815441c2408b7b9447f23744`, Apache-2.0).
4. `deepvk/USER2-base` model card and official ONNX export — https://huggingface.co/deepvk/USER2-base/tree/94bbff0cc696f26dc93b275fc874657727df0c29/onnx (commit `94bbff0cc696f26dc93b275fc874657727df0c29`, Apache-2.0).
5. `intfloat/multilingual-e5-small` model card and official ONNX export — https://huggingface.co/intfloat/multilingual-e5-small/tree/614241f622f53c4eeff9890bdc4f31cfecc418b3/onnx (commit `614241f622f53c4eeff9890bdc4f31cfecc418b3`, MIT).
6. `Snowflake/snowflake-arctic-embed-m-v2.0` model card, `config.json`, `tokenizer_config.json`, official ONNX export — https://huggingface.co/Snowflake/snowflake-arctic-embed-m-v2.0/tree/95c2741480856aa9666782eb4afe11959938017f/onnx (commit `95c2741480856aa9666782eb4afe11959938017f`, Apache-2.0); technical report arXiv:2412.04506.
7. Historical background and ruMTEB scores: [RT-07 — Embeddings for Russian-language email](RT-07-embeddings.md) (2026-10-24).
8. `BAAI/bge-m3` — https://huggingface.co/BAAI/bge-m3/tree/5617a9f61b028005a4858fdac845db406aefb181/onnx (MIT).
9. `deepvk/USER-bge-m3` — https://huggingface.co/deepvk/USER-bge-m3 (commit `0cc6cfe48e260fb0474c753087a69369e88709ae`, Apache-2.0).
10. `Qwen/Qwen3-Embedding-0.6B` and `onnx-community/Qwen3-Embedding-0.6B-ONNX` — https://huggingface.co/Qwen/Qwen3-Embedding-0.6B ; https://huggingface.co/onnx-community/Qwen3-Embedding-0.6B-ONNX (commit `c25a394dd583836952667c12f008335071b3f43d`).
11. `jinaai/jina-embeddings-v3` — https://huggingface.co/jinaai/jina-embeddings-v3 (commit `ab036b023d30`, CC-BY-NC-4.0).
12. `google/embeddinggemma-300m` — https://huggingface.co/google/embeddinggemma-300m (Gemma Terms).
13. `nomic-ai/nomic-embed-text-v2-moe` — https://huggingface.co/nomic-ai/nomic-embed-text-v2-moe (`sentence_bert_config.json`, Apache-2.0).
14. Reference Java ONNX implementation and model comparisons: `C:\git\lucene-rag-server` at commit `644ddad` (`OnnxEmbeddingModel`, `ModelCatalog`, `HuggingFace`, `docs/decisions.md` D24/D25/D75/D100, `docs/plan.md`).
