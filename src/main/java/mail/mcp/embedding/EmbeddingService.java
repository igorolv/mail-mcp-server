package mail.mcp.embedding;

import mail.mcp.model.AttachmentInfo;
import mail.mcp.model.MailChunk;
import mail.mcp.model.MailMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * The one selected local embedding model of a process: lazy shared initialization, model-specific
 * input formatting and batching, and one inference lock for the loaded session. The session lives
 * until {@link #close()} or CLI exit. Models are never loaded at startup or by reads.
 */
public final class EmbeddingService implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(EmbeddingService.class);

    @FunctionalInterface
    public interface BackendLoader {
        EmbeddingBackend load(Path dir, ModelSpec spec, OnnxDevice device, Path nativeCache) throws IOException;
    }

    private record Loaded(ModelSpec spec, EmbeddingBackend backend, int dimension, boolean cuda) { }

    private final Path dataDir;
    private final String modelId;
    private final OnnxDevice device;
    private final ModelFiles files;
    private final BackendLoader loader;
    private final Object loadLock = new Object();
    private final ReentrantLock inferenceLock = new ReentrantLock(true);
    private volatile Loaded loaded;
    private volatile boolean closed;

    public EmbeddingService(Path dataDir, String modelSetting, String onnxDevice) {
        this(dataDir, modelSetting, onnxDevice, new ModelFiles(), OnnxEmbeddingModel::open);
    }

    public EmbeddingService(Path dataDir, String modelSetting, String onnxDevice, BackendLoader loader) {
        this(dataDir, modelSetting, onnxDevice, new ModelFiles(), loader);
    }

    public EmbeddingService(Path dataDir, String modelSetting, String onnxDevice, ModelFiles files, BackendLoader loader) {
        String selected = ModelCatalog.selection(modelSetting);
        if (ModelCatalog.NONE.equals(selected)) {
            this.modelId = null;
        } else {
            this.modelId = selected;
        }
        this.dataDir = dataDir;
        this.device = OnnxDevice.parse(onnxDevice == null ? OnnxDevice.DEFAULT_SPEC : onnxDevice);
        this.files = files;
        this.loader = loader;
    }

    public static EmbeddingService disabled() {
        return new EmbeddingService(Paths.get("."), ModelCatalog.NONE, OnnxDevice.DEFAULT_SPEC,
                new ModelFiles(), (dir, spec, device, nativeCache) -> {
                    throw new IllegalStateException("Embeddings are disabled");
                });
    }

    public boolean enabled() { return modelId != null; }

    public String modelId() { return modelId; }

    public OnnxDevice device() { return device; }

    public Path modelDir() {
        return modelId == null ? null : files.modelDir(dataDir, modelId);
    }

    /** The selected model's specification; a manual model reads its {@code model.json}, never weights. */
    public ModelSpec spec() {
        if (modelId == null) { return null; }
        Loaded current = loaded;
        if (current != null) { return current.spec(); }
        ModelSpec builtIn = ModelCatalog.findBuiltIn(modelId).orElse(null);
        if (builtIn != null) { return builtIn; }
        return ModelCatalog.readCustomSpec(files.modelDir(dataDir, modelId), modelId);
    }

    /** The model version recorded in Lucene commit data; null when vectors are disabled. */
    public String vectorVersion() {
        ModelSpec spec = spec();
        return spec == null ? null : spec.vectorVersion();
    }

    /** First use by an indexing path: prepare built-in files, then verify and load the session. */
    public void prepareIndexing() {
        if (modelId == null) { return; }
        synchronized (loadLock) {
            if (closed) { throw new ModelUnavailableException("Embedding model service is closed"); }
            if (loaded != null) { return; }
            ModelSpec spec = resolveSpec();
            Path dir = files.modelDir(dataDir, modelId);
            files.ensureForIndexing(spec, dir);
            loadLocked(spec, dir);
        }
    }

    private ModelSpec resolveSpec() {
        ModelSpec builtIn = ModelCatalog.findBuiltIn(modelId).orElse(null);
        if (builtIn != null) { return builtIn; }
        return ModelCatalog.readCustomSpec(files.modelDir(dataDir, modelId), modelId);
    }

    private Loaded load() {
        if (modelId == null) {
            throw new ModelUnavailableException("Embeddings are disabled (MAIL_MCP_EMBEDDING_MODEL=none)");
        }
        if (closed) { throw new ModelUnavailableException("Embedding model service is closed"); }
        Loaded current = loaded;
        if (current != null) { return current; }
        synchronized (loadLock) {
            if (closed) { throw new ModelUnavailableException("Embedding model service is closed"); }
            if (loaded != null) { return loaded; }
            ModelSpec spec = resolveSpec();
            Path dir = files.modelDir(dataDir, modelId);
            files.verifyForRead(spec, dir);
            return loadLocked(spec, dir);
        }
    }

    private Loaded loadLocked(ModelSpec spec, Path dir) {
        if (loaded != null) { return loaded; }
        long start = System.nanoTime();
        EmbeddingBackend backend = null;
        try {
            backend = loader.load(dir, spec, device, dataDir.resolve("cache").resolve("djl"));
            if (backend == null) { throw new IOException("Model loader returned no model"); }
            Loaded created = new Loaded(spec, backend, backend.dimension(), backend.cuda());
            loaded = created;
            log.info("Embedding model '{}' loaded in {} ms on {} (batch={})", spec.id(),
                    (System.nanoTime() - start) / 1_000_000, backend.cuda() ? "CUDA" : "CPU",
                    OnnxEmbeddingModel.batchSize(spec, backend.cuda()));
            return created;
        } catch (ModelUnavailableException e) {
            closeBackend(backend);
            throw e;
        } catch (IOException | RuntimeException e) {
            closeBackend(backend);
            throw new ModelUnavailableException("Cannot load embedding model '" + spec.id() + "' from " + dir
                    + ": " + e.getMessage(), e);
        }
    }

    private static void closeBackend(EmbeddingBackend backend) {
        if (backend == null) { return; }
        try {
            backend.close();
        } catch (RuntimeException ignored) {
            // the load already failed
        }
    }

    /** Embeds a query without downloading or repairing files; shares the batch inference lock. */
    public float[] queryVector(String query) {
        if (modelId == null) {
            throw new ModelUnavailableException("Embeddings are disabled; search with mode lexical");
        }
        Loaded current = load();
        String input = queryInput(current.spec(), query);
        EmbeddingBackend.Batch batch = inferBatch(current, List.of(input), true);
        int dimension = validateBatch(batch, 1, current.dimension());
        if (current.dimension() > 0 && dimension != current.dimension()) {
            throw new ModelUnavailableException("Embedding model returned a different vector dimension");
        }
        return batch.vectors()[0];
    }

    private EmbeddingBackend.Batch inferBatch(Loaded current, List<String> texts, boolean query) {
        inferenceLock.lock();
        try {
            return current.backend().embed(texts);
        } catch (IOException | RuntimeException e) {
            if (query) {
                throw new ModelUnavailableException("Embedding query failed: " + e.getClass().getSimpleName(), e);
            }
            throw new EmbeddingFailureException("Embedding inference failed: " + e.getClass().getSimpleName(), e);
        } finally {
            inferenceLock.unlock();
        }
    }

    private int validateBatch(EmbeddingBackend.Batch batch, int expected, int knownDimension) {
        if (batch == null || batch.vectors() == null || batch.truncated() == null
                || batch.vectors().length != expected || batch.truncated().length != expected) {
            throw new EmbeddingFailureException("Model returned a malformed embedding batch");
        }
        int dimension = knownDimension > 0 ? knownDimension : 0;
        for (float[] vector : batch.vectors()) {
            if (vector == null || vector.length == 0) {
                throw new EmbeddingFailureException("Model returned a malformed embedding vector");
            }
            if (dimension == 0) { dimension = vector.length; }
            if (vector.length != dimension) {
                throw new EmbeddingFailureException("Model returned a malformed embedding dimension");
            }
            double norm = 0;
            for (float value : vector) {
                if (!Float.isFinite(value)) {
                    throw new EmbeddingFailureException("Model returned a malformed embedding vector");
                }
                norm += (double) value * value;
            }
            if (!Double.isFinite(norm) || norm <= 0) {
                throw new EmbeddingFailureException("Model returned a malformed embedding vector");
            }
        }
        return dimension;
    }

    /** Formats the raw query with the model's query prefix; truncation happens in the tokenizer. */
    public static String queryInput(ModelSpec spec, String query) {
        return spec.queryPrefix() + (query == null ? "" : query);
    }

    /**
     * Body: passage prefix, subject, heading path, text. Attachment: passage prefix, original display
     * name when present, heading path, text; the enclosing subject and numeric stored filename prefix
     * are excluded.
     */
    public static String passageInput(ModelSpec spec, MailMessage message, MailChunk chunk) {
        List<String> parts = new ArrayList<>();
        if (chunk.file() == null) {
            if (message != null) { add(parts, message.subject()); }
        } else if (message != null) {
            for (AttachmentInfo attachment : message.attachments()) {
                if (attachment.file().equals(chunk.file())) {
                    add(parts, attachment.name());
                    break;
                }
            }
        }
        add(parts, chunk.breadcrumb());
        add(parts, chunk.text());
        return spec.passagePrefix() + String.join("\n\n", parts);
    }

    private static void add(List<String> parts, String value) {
        if (value != null && !value.isBlank()) { parts.add(value); }
    }

    public IndexingRun newIndexingRun() {
        return new IndexingRun(this);
    }

    /** Counters and isolated per-message embedding for one indexing run. */
    public static final class IndexingRun {
        private final EmbeddingService service;
        private int embedded;
        private int truncated;

        private IndexingRun(EmbeddingService service) { this.service = service; }

        public EmbeddingStats stats() { return new EmbeddingStats(embedded, truncated); }

        /**
         * Returns one vector per chunk in chunk order, or null when vectors are disabled or there
         * is nothing to embed. A model-level failure is an {@link EmbeddingFailureException}.
         */
        public List<float[]> embed(MailMessage message, List<MailChunk> chunks) {
            if (!service.enabled()) { return null; }
            if (message == null || chunks == null || chunks.isEmpty()) { return null; }
            Loaded current = service.load();
            ModelSpec spec = current.spec();
            List<String> inputs = new ArrayList<>(chunks.size());
            for (MailChunk chunk : chunks) { inputs.add(passageInput(spec, message, chunk)); }
            int batchSize = OnnxEmbeddingModel.batchSize(spec, current.cuda());
            float[][] vectors = new float[chunks.size()][];
            boolean[] cut = new boolean[chunks.size()];
            int dimension = current.dimension();
            for (int from = 0; from < inputs.size(); from += batchSize) {
                int to = Math.min(inputs.size(), from + batchSize);
                List<String> batchInputs = inputs.subList(from, to);
                EmbeddingBackend.Batch batch = service.inferBatch(current, batchInputs, false);
                int batchDimension = service.validateBatch(batch, batchInputs.size(), dimension);
                if (dimension == 0) { dimension = batchDimension; }
                else if (batchDimension != dimension) {
                    throw new EmbeddingFailureException("Model returned a malformed embedding dimension");
                }
                for (int j = 0; j < batchInputs.size(); j++) {
                    vectors[from + j] = batch.vectors()[j];
                    cut[from + j] = batch.truncated()[j];
                }
            }
            int cutCount = 0;
            for (boolean value : cut) { if (value) { cutCount++; } }
            embedded += chunks.size();
            truncated += cutCount;
            return Arrays.asList(vectors);
        }

        /** Like {@link #embed}, but one failed message is warned about and published without vectors. */
        public List<float[]> embedOrEmpty(MailMessage message, List<MailChunk> chunks, Consumer<String> warning) {
            try {
                return embed(message, chunks);
            } catch (EmbeddingFailureException e) {
                if (warning != null) { warning.accept(e.getClass().getSimpleName()); }
                return null;
            }
        }
    }

    @Override public void close() {
        synchronized (loadLock) {
            closed = true;
            Loaded current = loaded;
            loaded = null;
            if (current != null) {
                try {
                    current.backend().close();
                } catch (RuntimeException e) {
                    log.warn("Cannot close embedding model: {}", e.getClass().getSimpleName());
                }
            }
        }
    }
}
