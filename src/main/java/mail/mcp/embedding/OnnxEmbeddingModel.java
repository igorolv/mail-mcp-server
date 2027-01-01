package mail.mcp.embedding;

import ai.djl.huggingface.tokenizers.Encoding;
import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtLoggingLevel;
import ai.onnxruntime.OrtProvider;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A local transformer encoder run in process by ONNX Runtime. Adapted from
 * {@code OnnxEmbeddingModel} in lucene-rag-server ({@code C:\git\lucene-rag-server}, 644ddad).
 *
 * <p>Tokenization uses the DJL Hugging Face tokenizer with both {@code modelMaxLength} and
 * {@code optMaxLength} set to the model limit, truncation and padding on. A graph with a rank-2
 * {@code sentence_embedding} output is only L2-normalized; a rank-3 output is pooled by the model's
 * configured mean or CLS mode and then normalized. CPU sessions use the RT-14 thread limit with
 * one inter-op thread. Device selection happens once when the session opens.
 */
public final class OnnxEmbeddingModel implements EmbeddingBackend {
    private static final Logger log = LoggerFactory.getLogger(OnnxEmbeddingModel.class);

    public static final String MODEL_FILE = ModelCatalog.MODEL_FILE;
    public static final String TOKENIZER_FILE = ModelCatalog.TOKENIZER_FILE;

    /** A session opened on a real device. */
    public record OpenedSession<S>(S session, boolean cuda) { }

    @FunctionalInterface
    interface SessionOpener<S> {
        S open(boolean cuda, int deviceId) throws Exception;
    }

    private final OrtEnvironment environment;
    private final OrtSession session;
    private final HuggingFaceTokenizer tokenizer;
    private final Set<String> inputs;
    private final String output;
    private final boolean cuda;
    private final boolean cls;
    private final int dimension;

    private OnnxEmbeddingModel(OrtEnvironment environment, OrtSession session, HuggingFaceTokenizer tokenizer,
                               String output, boolean cuda, boolean cls, int dimension) {
        this.environment = environment;
        this.session = session;
        this.tokenizer = tokenizer;
        this.inputs = session.getInputNames();
        this.output = output;
        this.cuda = cuda;
        this.cls = cls;
        this.dimension = dimension;
    }

    /**
     * Opens a model with the selected device. AUTO tries CUDA device 0 and falls back to CPU only
     * when CUDA initialization fails; CPU never touches CUDA; explicit CUDA requires that device.
     */
    public static OnnxEmbeddingModel open(Path dir, ModelSpec spec, OnnxDevice device, Path nativeCache)
            throws IOException {
        Path model = dir.resolve(MODEL_FILE);
        Path tokenizerFile = dir.resolve(TOKENIZER_FILE);
        for (Path file : List.of(model, tokenizerFile)) {
            if (!Files.isRegularFile(file)) { throw new IOException("Model file " + file + " is missing"); }
        }
        quietDjl(nativeCache);
        HuggingFaceTokenizer tokenizer = null;
        OrtSession session = null;
        try {
            tokenizer = HuggingFaceTokenizer.builder(Map.of("modelMaxLength", String.valueOf(spec.maxTokens())))
                    .optTokenizerPath(tokenizerFile)
                    .optAddSpecialTokens(true)
                    .optTruncation(true)
                    .optMaxLength(spec.maxTokens())
                    .optPadding(true)
                    .build();
            OrtEnvironment environment = OrtEnvironment.getEnvironment(
                    OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR, "mail-mcp-server");
            boolean hasCuda = OrtEnvironment.getAvailableProviders().contains(OrtProvider.CUDA);
            OpenedSession<OrtSession> opened = openSession(device, hasCuda,
                    (cuda, deviceId) -> createSession(environment, model, cuda, deviceId));
            session = opened.session();
            Set<String> outputs = session.getOutputNames();
            String output = outputs.contains("sentence_embedding") ? "sentence_embedding"
                    : outputs.contains("last_hidden_state") ? "last_hidden_state"
                    : outputs.contains("token_embeddings") ? "token_embeddings"
                    : outputs.iterator().next();
            Set<String> modelInputs = session.getInputNames();
            if (!modelInputs.contains("input_ids") || !modelInputs.contains("attention_mask")) {
                throw new IOException("The model " + model + " has inputs " + modelInputs
                        + "; input_ids and attention_mask are required");
            }
            boolean cls = "cls".equals(spec.pooling());
            int dimension = declaredDimension(session, output);
            log.info("Loaded ONNX model '{}' on {} (batch={})", spec.id(),
                    opened.cuda() ? "CUDA:" + device.deviceId() : "CPU", batchSize(spec, opened.cuda()));
            return new OnnxEmbeddingModel(environment, session, tokenizer, output, opened.cuda(), cls, dimension);
        } catch (Exception | LinkageError e) {
            if (tokenizer != null) { tokenizer.close(); }
            if (session != null) {
                try {
                    session.close();
                } catch (OrtException ignored) {
                    // the load already failed
                }
            }
            if (e instanceof IOException io) { throw io; }
            throw new IOException("Cannot load the model " + model + ": " + e.getMessage(), e);
        }
    }

    static <S> OpenedSession<S> openSession(OnnxDevice device, boolean cudaAvailable, SessionOpener<S> opener)
            throws IOException {
        return switch (device.mode()) {
            case CPU -> new OpenedSession<>(openCpu(opener), false);
            case CUDA -> {
                if (!cudaAvailable) {
                    throw new IOException("CUDA execution provider is not available; activate a CUDA capability or use "
                            + "MAIL_MCP_ONNX_DEVICE=cpu");
                }
                try {
                    yield new OpenedSession<>(opener.open(true, device.deviceId()), true);
                } catch (Exception | LinkageError e) {
                    if (e instanceof InterruptedException) { Thread.currentThread().interrupt(); }
                    throw new IOException("CUDA device " + device.deviceId() + " failed to initialize: "
                            + e.getMessage(), e);
                }
            }
            case AUTO -> {
                if (cudaAvailable) {
                    try {
                        yield new OpenedSession<>(opener.open(true, 0), true);
                    } catch (Exception | LinkageError e) {
                        if (e instanceof InterruptedException) { Thread.currentThread().interrupt(); }
                        log.warn("CUDA initialization failed ({}); falling back to CPU", e.getMessage());
                    }
                }
                yield new OpenedSession<>(openCpu(opener), false);
            }
        };
    }

    private static <S> S openCpu(SessionOpener<S> opener) throws IOException {
        try {
            return opener.open(false, 0);
        } catch (Exception | LinkageError e) {
            if (e instanceof InterruptedException) { Thread.currentThread().interrupt(); }
            throw new IOException("CPU session failed to initialize: " + e.getMessage(), e);
        }
    }

    private static OrtSession createSession(OrtEnvironment environment, Path model, boolean cuda, int deviceId)
            throws OrtException {
        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            options.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR);
            if (cuda) {
                options.addCUDA(deviceId);
            } else {
                options.setIntraOpNumThreads(cpuThreads(Runtime.getRuntime().availableProcessors()));
                options.setInterOpNumThreads(1);
            }
            return environment.createSession(model.toString(), options);
        }
    }

    /** RT-14 CPU thread limit: half the logical processors, clamped to one through four. */
    public static int cpuThreads(int availableProcessors) {
        return Math.max(1, Math.min(4, Math.max(1, availableProcessors) / 2));
    }

    public static int batchSize(ModelSpec spec, boolean cuda) {
        return Math.max(1, cuda ? spec.cudaBatchSize() : spec.cpuBatchSize());
    }

    @Override public boolean cuda() { return cuda; }

    @Override public int dimension() { return dimension; }

    @Override public Batch embed(List<String> texts) throws IOException {
        int n = texts.size();
        if (n == 0) { return new Batch(new float[0][], new boolean[0]); }
        List<Integer> order = new ArrayList<>(n);
        for (int i = 0; i < n; i++) { order.add(i); }
        order.sort(Comparator.comparingInt((Integer i) -> texts.get(i).length()).thenComparingInt(i -> i));
        List<String> sorted = new ArrayList<>(n);
        for (int i : order) { sorted.add(texts.get(i)); }
        Encoding[] encodings = tokenizer.batchEncode(sorted);
        if (encodings.length != n) {
            throw new IOException("Tokenizer returned " + encodings.length + " encodings for " + n + " texts");
        }
        float[][] sortedVectors = run(encodings);
        float[][] vectors = new float[n][];
        boolean[] truncated = new boolean[n];
        for (int j = 0; j < n; j++) {
            int original = order.get(j);
            vectors[original] = sortedVectors[j];
            truncated[original] = encodings[j].exceedMaxLength();
        }
        return new Batch(vectors, truncated);
    }

    private float[][] run(Encoding[] encodings) throws IOException {
        int n = encodings.length;
        long[][] ids = new long[n][];
        long[][] mask = new long[n][];
        long[][] types = new long[n][];
        for (int i = 0; i < n; i++) {
            ids[i] = encodings[i].getIds();
            mask[i] = encodings[i].getAttentionMask();
            types[i] = encodings[i].getTypeIds();
            if (ids[i] == null || mask[i] == null || types[i] == null || ids[i].length != mask[i].length
                    || ids[i].length == 0) {
                throw new IOException("Malformed tokenizer output");
            }
        }
        Map<String, OnnxTensor> feed = new LinkedHashMap<>();
        try {
            feed.put("input_ids", OnnxTensor.createTensor(environment, ids));
            feed.put("attention_mask", OnnxTensor.createTensor(environment, mask));
            if (inputs.contains("token_type_ids")) {
                feed.put("token_type_ids", OnnxTensor.createTensor(environment, types));
            }
            try (OrtSession.Result result = session.run(feed, Set.of(output))) {
                OnnxValue value = result.get(output).orElseThrow(() -> new IOException("The model gave no " + output));
                Object raw = value.getValue();
                if (raw instanceof float[][] pooled) {
                    if (pooled.length != n) { throw new IOException("Malformed model output batch size"); }
                    for (float[] vector : pooled) { normalize(vector); }
                    return pooled;
                }
                if (raw instanceof float[][][] states) {
                    if (states.length != n) { throw new IOException("Malformed model output batch size"); }
                    return cls ? first(states) : pooled(states, mask);
                }
                throw new IOException("The model output " + output + " is not a float tensor of rank 2 or 3");
            }
        } catch (OrtException e) {
            throw new IOException("The model failed to run: " + e.getMessage(), e);
        } finally {
            feed.values().forEach(OnnxTensor::close);
        }
    }

    /** The state of the first token of each text, scaled to unit length. */
    static float[][] first(float[][][] states) throws IOException {
        float[][] result = new float[states.length][];
        for (int i = 0; i < states.length; i++) {
            if (states[i] == null || states[i].length == 0 || states[i][0] == null) {
                throw new IOException("Malformed model output states");
            }
            result[i] = states[i][0].clone();
            normalize(result[i]);
        }
        return result;
    }

    /** Mean of the token states under the attention mask, scaled to unit length. */
    static float[][] pooled(float[][][] states, long[][] mask) throws IOException {
        if (mask == null || mask.length != states.length) {
            throw new IOException("Malformed model output mask");
        }
        float[][] result = new float[states.length][];
        for (int i = 0; i < states.length; i++) {
            if (states[i] == null || states[i].length == 0 || states[i][0] == null
                    || mask[i] == null || mask[i].length != states[i].length) {
                throw new IOException("Malformed model output states");
            }
            int dimension = states[i][0].length;
            if (dimension == 0) { throw new IOException("Malformed model output dimension"); }
            float[] sum = new float[dimension];
            int count = 0;
            for (int t = 0; t < states[i].length; t++) {
                if (mask[i][t] == 0) { continue; }
                if (states[i][t] == null || states[i][t].length != dimension) {
                    throw new IOException("Malformed model output states");
                }
                count++;
                for (int d = 0; d < dimension; d++) { sum[d] += states[i][t][d]; }
            }
            if (count == 0) { throw new IOException("Malformed model output mask"); }
            for (int d = 0; d < dimension; d++) { sum[d] /= count; }
            normalize(sum);
            result[i] = sum;
        }
        return result;
    }

    static void normalize(float[] vector) throws IOException {
        if (vector == null || vector.length == 0) { throw new IOException("Malformed embedding vector"); }
        double norm = 0;
        for (float v : vector) {
            if (!Float.isFinite(v)) { throw new IOException("Malformed embedding vector"); }
            norm += (double) v * v;
        }
        norm = Math.sqrt(norm);
        if (!Double.isFinite(norm) || norm <= 0) { throw new IOException("Malformed embedding vector"); }
        for (int d = 0; d < vector.length; d++) {
            vector[d] = (float) (vector[d] / norm);
            if (!Float.isFinite(vector[d])) { throw new IOException("Malformed embedding vector"); }
        }
    }

    private static int declaredDimension(OrtSession session, String output) {
        try {
            NodeInfo node = session.getOutputInfo().get(output);
            if (node != null && node.getInfo() instanceof TensorInfo tensor) {
                long[] shape = tensor.getShape();
                long last = shape.length == 0 ? -1 : shape[shape.length - 1];
                return last > 0 ? (int) last : 0;
            }
        } catch (OrtException e) {
            // discovered on the first batch
        }
        return 0;
    }

    /** Switches off DJL's telemetry probe and keeps its native library under the data directory. */
    private static void quietDjl(Path nativeCache) {
        setIfAbsent("OPT_OUT_TRACKING", "true");
        setIfAbsent("ai.djl.offline", "true");
        if (System.getenv("DJL_CACHE_DIR") == null && System.getenv("ENGINE_CACHE_DIR") == null) {
            setIfAbsent("DJL_CACHE_DIR", nativeCache.toString());
            setIfAbsent("ENGINE_CACHE_DIR", nativeCache.toString());
        }
    }

    private static void setIfAbsent(String property, String value) {
        if (System.getProperty(property) == null) { System.setProperty(property, value); }
    }

    @Override public void close() {
        tokenizer.close();
        try {
            session.close();
        } catch (OrtException e) {
            // nothing to do when closing
        }
    }
}
