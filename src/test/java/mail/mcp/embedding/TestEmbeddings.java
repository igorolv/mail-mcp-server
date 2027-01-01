package mail.mcp.embedding;

import mail.mcp.TestSettings;
import mail.mcp.config.MailMcpProperties;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/** Synthetic local model files and deterministic fake embedding backends; no weights or network. */
public final class TestEmbeddings {
    public static final String MODEL_ID = "test-model";

    private TestEmbeddings() { }

    public static void install(Path dataDir) {
        install(dataDir, MODEL_ID, "test-v1", 4096, 1, 4);
    }

    public static void install(Path dataDir, String id, String version, int maxTokens, int cpuBatch, int cudaBatch) {
        Path dir = dataDir.resolve("models").resolve(id);
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("model.json"), "{\"vectorVersion\":\"" + version
                    + "\",\"maxTokens\":" + maxTokens + ",\"queryPrefix\":\"q: \",\"passagePrefix\":\"p: \""
                    + ",\"pooling\":\"mean\",\"cpuBatchSize\":" + cpuBatch + ",\"cudaBatchSize\":" + cudaBatch + "}");
            Files.writeString(dir.resolve("model.onnx"), "synthetic onnx model bytes", StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("tokenizer.json"), "{}", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public static MailMcpProperties properties(Path dataDir, String modelId) {
        return TestSettings.properties(dataDir.toString(), modelId, "cpu");
    }

    public static MailMcpProperties properties(Path dataDir, String modelId, String device) {
        return TestSettings.properties(dataDir.toString(), modelId, device);
    }

    public static EmbeddingService create(MailMcpProperties properties, EmbeddingService.BackendLoader loader) {
        return properties.embeddingService(loader);
    }

    public static EmbeddingService service(Path dataDir, String version, int dimension, int batchSize,
                                           FakeBackend backend) {
        install(dataDir, MODEL_ID, version, 4096, batchSize, batchSize);
        backend.dimension = dimension;
        return properties(dataDir, MODEL_ID).embeddingService(
                (dir, spec, device, nativeCache) -> backend);
    }

    public static EmbeddingService service(Path dataDir, String version, int dimension, FakeBackend backend) {
        return service(dataDir, version, dimension, 1, backend);
    }

    public static float[] unitVector(int dimension, int componentIndex) {
        float[] vector = new float[dimension];
        vector[componentIndex] = 1f;
        return vector;
    }

    public static float[] defaultVector(String text, int dimension) {
        float[] vector = new float[dimension];
        int seed = text.hashCode();
        double norm = 0;
        for (int i = 0; i < dimension; i++) {
            seed = seed * 1103515245 + 12345;
            float value = ((seed >>> 8) % 2001) - 1000;
            if (value == 0f) { value = 1f; }
            vector[i] = value;
            norm += value * value;
        }
        float length = (float) Math.sqrt(norm);
        for (int i = 0; i < dimension; i++) { vector[i] /= length; }
        return vector;
    }

    public static EmbeddingBackend.Batch batch(List<String> texts, int dimension, Predicate<String> truncated) {
        float[][] vectors = new float[texts.size()][];
        boolean[] cut = new boolean[texts.size()];
        for (int i = 0; i < texts.size(); i++) {
            vectors[i] = defaultVector(texts.get(i), dimension);
            cut[i] = truncated.test(texts.get(i));
        }
        return new EmbeddingBackend.Batch(vectors, cut);
    }

    @FunctionalInterface
    public interface Responder {
        EmbeddingBackend.Batch respond(List<String> texts) throws IOException;
    }

    /** Records batches and can simulate concurrency, failures and custom vectors. */
    public static final class FakeBackend implements EmbeddingBackend {
        public final List<List<String>> batches = Collections.synchronizedList(new ArrayList<>());
        public final AtomicInteger calls = new AtomicInteger();
        public final AtomicInteger active = new AtomicInteger();
        public final AtomicInteger maxActive = new AtomicInteger();
        public final AtomicInteger closes = new AtomicInteger();
        public final AtomicInteger opens = new AtomicInteger();
        public volatile int dimension = 4;
        public volatile boolean cuda = false;
        public volatile Responder responder = texts -> batch(texts, dimension, text -> false);

        @Override public EmbeddingBackend.Batch embed(List<String> texts) throws IOException {
            opens.incrementAndGet();
            int current = active.incrementAndGet();
            maxActive.accumulateAndGet(current, Math::max);
            calls.incrementAndGet();
            batches.add(List.copyOf(texts));
            try {
                return responder.respond(texts);
            } finally {
                active.decrementAndGet();
            }
        }

        @Override public boolean cuda() { return cuda; }

        @Override public int dimension() { return dimension; }

        @Override public void close() { closes.incrementAndGet(); }
    }
}
