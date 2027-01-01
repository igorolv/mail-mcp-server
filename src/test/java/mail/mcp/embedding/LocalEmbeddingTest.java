package mail.mcp.embedding;

import mail.mcp.TestSettings;
import mail.mcp.config.JsonConfig;
import mail.mcp.connections.AuthKind;
import mail.mcp.connections.ConnectionDefinition;
import mail.mcp.connections.ConnectionRegistry;
import mail.mcp.connections.ConnectionType;
import mail.mcp.index.MailIndex;
import mail.mcp.index.MailIndexReader;
import mail.mcp.index.SearchField;
import mail.mcp.model.AttachmentInfo;
import mail.mcp.model.MailChunk;
import mail.mcp.model.MailMessage;
import mail.mcp.model.MessageMeta;
import mail.mcp.model.MessageState;
import mail.mcp.redaction.SecretRedactor;
import mail.mcp.tools.SearchTools;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalEmbeddingTest {
    @TempDir Path temp;

    @Test void sharesModelUntilShutdown() throws Exception {
        Path data = temp.resolve("data");
        TestEmbeddings.install(data);
        var backend = new TestEmbeddings.FakeBackend();
        backend.dimension = 4;
        var loads = new AtomicInteger();
        EmbeddingService.BackendLoader loader = (dir, spec, device, nativeCache) -> {
            loads.incrementAndGet();
            try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return backend;
        };
        var service = TestEmbeddings.create(TestEmbeddings.properties(data, TestEmbeddings.MODEL_ID), loader);
        assertThat(loads.get()).isZero();
        assertThat(backend.opens.get()).isZero();

        // Lexical reads in a connection never initialize the model.
        Path connectionDir = temp.resolve("lexical");
        var mapper = new JsonConfig().mailMcpObjectMapper();
        var definition = new ConnectionDefinition("local", null, ConnectionType.IMAP, AuthKind.APP_PASSWORD,
                null, null, connectionDir, null);
        var registry = new ConnectionRegistry(List.of(definition), d -> { throw new AssertionError("no source"); });
        String lexicalKey = new java.util.UUID(0, 1).toString();
        try (var index = MailIndex.openWriter(connectionDir)) {
            index.put(new MessageMeta(lexicalKey, "f1", "INBOX", "1", 0, null, Instant.now(), MessageState.CONVERTED, null),
                    new MailMessage("Lexical subject", null, null, null, null, null, null, null, null),
                    List.of(new MailChunk(null, 0, null, "Needle body")));
            index.commit();
        }
        var tools = new SearchTools(registry, mapper, new SecretRedactor(false), service, TestSettings.DEFAULTS.search());
        assertThat(tools.search("local", "needle", "body", null, null, null).mode()).isEqualTo("lexical");
        assertThat(tools.search("local", "needle", "body", null, null, null, null, null, null, "lexical").total()).isOne();
        assertThat(loads.get()).isZero();
        assertThat(backend.opens.get()).isZero();

        // Concurrent first use initializes the shared model once.
        var pool = Executors.newFixedThreadPool(4);
        var go = new CountDownLatch(1);
        List<java.util.concurrent.Future<float[]>> futures = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            futures.add(pool.submit(() -> {
                go.await();
                return service.queryVector("first use");
            }));
        }
        go.countDown();
        for (var future : futures) { assertThat(future.get(10, TimeUnit.SECONDS)).hasSize(4); }
        assertThat(loads.get()).isEqualTo(1);
        assertThat(service.vectorVersion()).isEqualTo("test-v1");

        // Reads and operations across connections reuse the same session.
        Path secondDir = temp.resolve("second");
        var secondRegistry = new ConnectionRegistry(List.of(new ConnectionDefinition("other", null,
                ConnectionType.IMAP, AuthKind.APP_PASSWORD, null, null, secondDir, null)),
                d -> { throw new AssertionError("no source"); });
        String otherKey = new java.util.UUID(0, 2).toString();
        try (var index = MailIndex.openWriter(secondDir, false, "test-v1")) {
            index.put(new MessageMeta(otherKey, "f1", "INBOX", "2", 0, null, Instant.now(), MessageState.CONVERTED, null),
                    new MailMessage("Other", null, null, null, null, null, null, null, null),
                    List.of(new MailChunk(null, 0, null, "Other body")),
                    List.of(TestEmbeddings.unitVector(4, 0)));
            index.commit();
        }
        var other = new SearchTools(secondRegistry, mapper, new SecretRedactor(false), service, TestSettings.DEFAULTS.search());
        assertThat(other.search("other", "other", "body", null, null, null, null, null, null, "hybrid").mode())
                .isEqualTo("hybrid");
        assertThat(loads.get()).isEqualTo(1);
        assertThat(backend.closes.get()).isZero();

        service.close();
        assertThat(backend.closes.get()).isEqualTo(1);
        assertThatThrownBy(() -> service.queryVector("after shutdown")).isInstanceOf(ModelUnavailableException.class);

        // Failed initialization is not cached and releases nothing half-loaded; a later use can succeed.
        var failingLoads = new AtomicInteger();
        var recovered = new TestEmbeddings.FakeBackend();
        recovered.dimension = 4;
        try (var retry = TestEmbeddings.create(TestEmbeddings.properties(data, TestEmbeddings.MODEL_ID),
                (dir, spec, device, nativeCache) -> {
                    if (failingLoads.incrementAndGet() == 1) { throw new IOException("synthetic load failure"); }
                    return recovered;
                })) {
            assertThatThrownBy(retry::prepareIndexing)
                    .isInstanceOf(ModelUnavailableException.class).hasMessageContaining("synthetic load failure");
            assertThat(retry.queryVector("retry")).hasSize(4);
            assertThat(failingLoads.get()).isEqualTo(2);
        }
        assertThat(recovered.closes.get()).isEqualTo(1);
    }

    @Test void shutdownWaitsForActiveInference() throws Exception {
        TestEmbeddings.install(temp);
        var backend = new TestEmbeddings.FakeBackend();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        backend.responder = texts -> {
            started.countDown();
            try { release.await(10, TimeUnit.SECONDS); }
            catch (InterruptedException e) { throw new IOException(e); }
            return TestEmbeddings.batch(texts, 4, text -> false);
        };
        try (var service = TestEmbeddings.create(TestEmbeddings.properties(temp, TestEmbeddings.MODEL_ID),
                (dir, spec, device, cache) -> backend);
             var pool = Executors.newFixedThreadPool(2)) {
            var query = pool.submit(() -> service.queryVector("first"));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            var closing = pool.submit(service::close);
            try {
                assertThatThrownBy(() -> closing.get(200, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                assertThat(backend.closes.get()).isZero();
            } finally { release.countDown(); }
            assertThat(query.get(5, TimeUnit.SECONDS)).hasSize(4);
            closing.get(5, TimeUnit.SECONDS);
            assertThat(backend.closes.get()).isOne();
            assertThatThrownBy(() -> service.queryVector("after")).isInstanceOf(ModelUnavailableException.class);
        }
    }

    @Test void serializesInferencePerBatch() throws Exception {
        Path data = temp.resolve("serialize");
        TestEmbeddings.install(data, TestEmbeddings.MODEL_ID, "test-v1", 4096, 1, 1);
        var backend = new TestEmbeddings.FakeBackend();
        backend.dimension = 4;
        backend.responder = texts -> {
            try { Thread.sleep(15); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return TestEmbeddings.batch(texts, backend.dimension, text -> false);
        };
        var service = TestEmbeddings.create(TestEmbeddings.properties(data, TestEmbeddings.MODEL_ID),
                (dir, spec, device, nativeCache) -> backend);
        service.prepareIndexing();
        var message = new MailMessage("Subject", null, null, null, null, null, null, null, null);
        var chunks = List.of(new MailChunk(null, 0, null, "one"), new MailChunk(null, 1, null, "two"),
                new MailChunk(null, 2, null, "three"));
        var pool = Executors.newFixedThreadPool(4);
        var go = new CountDownLatch(1);
        List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            futures.add(pool.submit(() -> {
                go.await();
                for (int j = 0; j < 3; j++) { service.queryVector("query-" + j); }
                return null;
            }));
        }
        futures.add(pool.submit(() -> {
            go.await();
            var vectors = service.newIndexingRun().embed(message, chunks);
            assertThat(vectors).hasSize(3);
            return null;
        }));
        go.countDown();
        for (var future : futures) { future.get(30, TimeUnit.SECONDS); }
        pool.shutdownNow();
        assertThat(backend.maxActive.get()).isEqualTo(1);
        assertThat(backend.batches).as("3 query batches and 3 per-chunk indexing batches").hasSize(9);

        // The query can run between batches of one message rather than waiting for the whole message.
        var slowBackend = new TestEmbeddings.FakeBackend();
        slowBackend.dimension = 4;
        slowBackend.responder = texts -> {
            try { Thread.sleep(25); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return TestEmbeddings.batch(texts, slowBackend.dimension, text -> false);
        };
        Path slowData = temp.resolve("slow");
        TestEmbeddings.install(slowData, TestEmbeddings.MODEL_ID, "test-v1", 4096, 1, 1);
        try (var slow = TestEmbeddings.create(TestEmbeddings.properties(slowData, TestEmbeddings.MODEL_ID),
                (dir, spec, device, nativeCache) -> slowBackend)) {
            slow.prepareIndexing();
            var manyChunks = new ArrayList<MailChunk>();
            for (int i = 0; i < 30; i++) { manyChunks.add(new MailChunk(null, i, null, "chunk " + i)); }
            var embedFuture = poolFuture(() -> slow.newIndexingRun().embed(message, manyChunks));
            Thread.sleep(50);
            long started = System.nanoTime();
            assertThat(slow.queryVector("between batches")).hasSize(4);
            long elapsedMs = (System.nanoTime() - started) / 1_000_000;
            assertThat(elapsedMs).as("query did not wait for the whole message").isLessThan(400);
            assertThat(embedFuture.get(5, TimeUnit.SECONDS)).hasSize(30);
            assertThat(slowBackend.maxActive.get()).isEqualTo(1);
        }

        // A failed batch still releases the lock.
        var failing = new TestEmbeddings.FakeBackend();
        failing.dimension = 4;
        failing.responder = texts -> { throw new IOException("synthetic inference failure"); };
        Path failData = temp.resolve("fail");
        TestEmbeddings.install(failData, TestEmbeddings.MODEL_ID, "test-v1", 4096, 1, 1);
        try (var failService = TestEmbeddings.create(TestEmbeddings.properties(failData, TestEmbeddings.MODEL_ID),
                (dir, spec, device, nativeCache) -> failing)) {
            failService.prepareIndexing();
            var run = failService.newIndexingRun();
            assertThat(run.embedOrEmpty(message, List.of(new MailChunk(null, 0, null, "x")), type -> { })).isNull();
            failing.responder = texts -> TestEmbeddings.batch(texts, failing.dimension, text -> false);
            assertThat(failService.queryVector("after failure")).hasSize(4);
        }
    }

    private static <T> java.util.concurrent.Future<T> poolFuture(java.util.concurrent.Callable<T> callable) {
        return Executors.newSingleThreadExecutor().submit(callable);
    }

    @Test void selectsDeviceAtSessionOpen() throws Exception {
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        OnnxEmbeddingModel.SessionOpener<String> ok = (cuda, id) -> {
            calls.add((cuda ? "cuda:" : "cpu:") + id);
            return cuda ? "cuda-session" : "cpu-session";
        };
        assertThat(OnnxEmbeddingModel.openSession(OnnxDevice.AUTO, true, ok))
                .isEqualTo(new OnnxEmbeddingModel.OpenedSession<>("cuda-session", true));
        assertThat(calls).containsExactly("cuda:0");
        calls.clear();
        OnnxEmbeddingModel.SessionOpener<String> cudaFails = (cuda, id) -> {
            calls.add((cuda ? "cuda:" : "cpu:") + id);
            if (cuda) { throw new UnsatisfiedLinkError("synthetic CUDA init failure"); }
            return "cpu-session";
        };
        assertThat(OnnxEmbeddingModel.openSession(OnnxDevice.AUTO, true, cudaFails))
                .isEqualTo(new OnnxEmbeddingModel.OpenedSession<>("cpu-session", false));
        assertThat(calls).containsExactly("cuda:0", "cpu:0");
        calls.clear();
        assertThat(OnnxEmbeddingModel.openSession(OnnxDevice.AUTO, false, ok))
                .isEqualTo(new OnnxEmbeddingModel.OpenedSession<>("cpu-session", false));
        assertThat(calls).containsExactly("cpu:0");
        calls.clear();
        assertThat(OnnxEmbeddingModel.openSession(OnnxDevice.CPU, true, ok))
                .isEqualTo(new OnnxEmbeddingModel.OpenedSession<>("cpu-session", false));
        assertThat(calls).containsExactly("cpu:0");
        calls.clear();
        assertThat(OnnxEmbeddingModel.openSession(new OnnxDevice(OnnxDevice.Mode.CUDA, 7), true, ok))
                .isEqualTo(new OnnxEmbeddingModel.OpenedSession<>("cuda-session", true));
        assertThat(calls).containsExactly("cuda:7");
        calls.clear();
        assertThatThrownBy(() -> OnnxEmbeddingModel.openSession(OnnxDevice.parse("cuda:2"), false, ok))
                .isInstanceOf(IOException.class).hasMessageContaining("CUDA execution provider");
        assertThat(calls).isEmpty();
        assertThatThrownBy(() -> OnnxEmbeddingModel.openSession(OnnxDevice.parse("cuda:2"), true,
                (cuda, id) -> { throw new IOException("device missing"); }))
                .isInstanceOf(IOException.class).hasMessageContaining("CUDA device 2 failed");
        assertThat(OnnxDevice.parse(null)).isEqualTo(OnnxDevice.AUTO);
        assertThat(OnnxDevice.parse("CPU").mode()).isEqualTo(OnnxDevice.Mode.CPU);
        assertThat(OnnxDevice.parse("cuda:3")).isEqualTo(new OnnxDevice(OnnxDevice.Mode.CUDA, 3));
        assertThatThrownBy(() -> OnnxDevice.parse("cuda:-1")).isInstanceOf(IllegalArgumentException.class);

        // Device selection never changes the model's vector version.
        Path data = temp.resolve("device-version");
        TestEmbeddings.install(data);
        var backendCpu = new TestEmbeddings.FakeBackend();
        var backendCuda = new TestEmbeddings.FakeBackend();
        try (var cpu = new EmbeddingService(data, TestEmbeddings.MODEL_ID, "cpu", TestSettings.modelFiles(),
                (dir, spec, device, nativeCache) -> backendCpu);
             var cuda = new EmbeddingService(data, TestEmbeddings.MODEL_ID, "cuda:1", TestSettings.modelFiles(),
                     (dir, spec, device, nativeCache) -> backendCuda)) {
            assertThat(cpu.vectorVersion()).isEqualTo("test-v1").isEqualTo(cuda.vectorVersion());
            cpu.prepareIndexing();
            assertThat(cpu.vectorVersion()).isEqualTo("test-v1").isEqualTo(cuda.vectorVersion());
        }

        assertThat(OnnxEmbeddingModel.cpuThreads(1)).isEqualTo(1);
        assertThat(OnnxEmbeddingModel.cpuThreads(2)).isEqualTo(1);
        assertThat(OnnxEmbeddingModel.cpuThreads(3)).isEqualTo(1);
        assertThat(OnnxEmbeddingModel.cpuThreads(4)).isEqualTo(2);
        assertThat(OnnxEmbeddingModel.cpuThreads(6)).isEqualTo(3);
        assertThat(OnnxEmbeddingModel.cpuThreads(8)).isEqualTo(4);
        assertThat(OnnxEmbeddingModel.cpuThreads(12)).isEqualTo(4);
        assertThat(OnnxEmbeddingModel.cpuThreads(32)).isEqualTo(4);
        assertThat(OnnxEmbeddingModel.cpuThreads(0)).isEqualTo(1);
    }

    @Test void formatsAndTruncatesOnlyModelInput() throws Exception {
        Path data = temp.resolve("format");
        TestEmbeddings.install(data, TestEmbeddings.MODEL_ID, "test-v1", 80, 1, 4);
        var backend = new TestEmbeddings.FakeBackend();
        backend.dimension = 4;
        List<String> inputs = Collections.synchronizedList(new ArrayList<>());
        backend.responder = texts -> {
            inputs.addAll(texts);
            return TestEmbeddings.batch(texts, backend.dimension, text -> text.length() + 2 > 80);
        };
        var service = TestEmbeddings.create(TestEmbeddings.properties(data, TestEmbeddings.MODEL_ID),
                (dir, spec, device, nativeCache) -> backend);
        service.prepareIndexing();
        var attachment = new AttachmentInfo("3__contract_notes.txt", "contract_notes.txt", "text/plain", 1,
                null, false, null, null);
        var unnamed = new AttachmentInfo("2__raw.bin", null, "application/octet-stream", 1, null, false, null, null);
        var message = new MailMessage("Subject Hidden From Attachment", List.of(), null, null, Instant.now(),
                null, null, null, List.of(unnamed, attachment));
        String bodyText = "Body tail";
        String longText = "Attachment start " + "filler ".repeat(30) + "AttachmentTinyTailMarker";
        String unnamedText = "Raw attachment text";
        var chunks = List.of(
                new MailChunk(null, 0, "Intro", bodyText),
                new MailChunk("2__raw.bin", 0, "Raw", unnamedText),
                new MailChunk("3__contract_notes.txt", 0, "Terms", longText));
        var run = service.newIndexingRun();
        var vectors = run.embed(message, chunks);
        assertThat(vectors).hasSize(3).allSatisfy(vector -> assertThat(vector).hasSize(4));
        assertThat(run.stats()).isEqualTo(new EmbeddingStats(3, 1));
        assertThat(inputs).hasSize(3);
        assertThat(inputs.get(0)).isEqualTo("p: Subject Hidden From Attachment\n\nIntro\n\nBody tail");
        assertThat(inputs.get(1)).isEqualTo("p: Raw\n\nRaw attachment text").doesNotContain("2__", "Subject Hidden");
        assertThat(inputs.get(2)).isEqualTo("p: contract_notes.txt\n\nTerms\n\n" + longText)
                .doesNotContain("3__", "Subject Hidden").contains("AttachmentTinyTailMarker");
        assertThat(service.queryVector("  Raw Query Keep Case  ")).hasSize(4);
        assertThat(inputs.getLast()).isEqualTo("q:   Raw Query Keep Case  ");

        // The stored text keeps the full tail even when the model input was truncated.
        Path connectionDir = temp.resolve("connection");
        var meta = new MessageMeta("a", "f1", "INBOX", "1", 0, null, Instant.now(), MessageState.CONVERTED, null);
        try (var index = MailIndex.openWriter(connectionDir, false, "test-v1")) {
            index.put(meta, message, chunks, vectors);
            index.commit();
        }
        try (var reader = MailIndexReader.open(connectionDir).orElseThrow()) {
            var hit = reader.search("AttachmentTinyTailMarker", SearchField.ATTACHMENT_TEXT, null, 0, 10)
                    .hits().getFirst();
            assertThat(hit.card().key()).isEqualTo("a");
            assertThat(reader.passage("a", "3__contract_notes.txt", 0, 1).text()).isEqualTo(longText);
            assertThat(hit.snippet()).contains("**AttachmentTinyTailMarker**");
            assertThat(reader.passage("a", "3__contract_notes.txt", 0, 1).text()).isEqualTo(longText);
            assertThat(reader.search("Raw attachment", SearchField.ATTACHMENT_TEXT, null, 0, 10).total()).isOne();
        }
    }

    @Test void preservesBatchOrderAndNormalizes() throws Exception {
        var spec = ModelCatalog.defaultSpec();
        assertThat(spec.cpuBatchSize()).isEqualTo(1);
        assertThat(spec.cudaBatchSize()).isEqualTo(4);
        assertThat(OnnxEmbeddingModel.batchSize(spec, false)).isEqualTo(1);
        assertThat(OnnxEmbeddingModel.batchSize(spec, true)).isEqualTo(4);
        Path configDir = temp.resolve("config");
        Files.createDirectories(configDir);
        Files.writeString(configDir.resolve("model.json"), "{\"vectorVersion\":\"v1\",\"maxTokens\":512}");
        Files.writeString(configDir.resolve("model.onnx"), "x");
        Files.writeString(configDir.resolve("tokenizer.json"), "{}");
        var defaults = ModelCatalog.readCustomSpec(configDir, "custom");
        assertThat(defaults.queryPrefix()).isEmpty();
        assertThat(defaults.passagePrefix()).isEmpty();
        assertThat(defaults.pooling()).isEqualTo("mean");
        assertThat(defaults.cpuBatchSize()).isEqualTo(1);
        assertThat(defaults.cudaBatchSize()).isEqualTo(4);
        Files.writeString(configDir.resolve("model.json"),
                "{\"vectorVersion\":\"v1\",\"maxTokens\":512,\"queryPrefix\":\"q: \",\"passagePrefix\":\"p: \","
                        + "\"pooling\":\"cls\",\"cpuBatchSize\":2,\"cudaBatchSize\":3}");
        assertThat(ModelCatalog.readCustomSpec(configDir, "custom")).isEqualTo(new ModelSpec("custom", "v1", 512,
                "q: ", "p: ", "cls", 2, 3, false, null, null, List.of()));
        Files.writeString(configDir.resolve("model.json"), "{\"vectorVersion\":\"v1\",\"maxTokens\":0}");
        assertThatThrownBy(() -> ModelCatalog.readCustomSpec(configDir, "custom"))
                .isInstanceOf(ModelUnavailableException.class).hasMessageContaining("maxTokens");
        Files.writeString(configDir.resolve("model.json"), "{\"vectorVersion\":\"v1\"}");
        assertThatThrownBy(() -> ModelCatalog.readCustomSpec(configDir, "custom"))
                .isInstanceOf(ModelUnavailableException.class).hasMessageContaining("maxTokens");

        // Batch sizes follow the model and actual device; order stays aligned with input chunks.
        for (boolean cuda : new boolean[] {false, true}) {
            Path data = temp.resolve("batch-" + cuda);
            TestEmbeddings.install(data, TestEmbeddings.MODEL_ID, "test-v1", 4096, 2, 3);
            var backend = new TestEmbeddings.FakeBackend();
            backend.dimension = 8;
            backend.cuda = cuda;
            backend.responder = texts -> {
                float[][] vectors = new float[texts.size()][];
                for (int i = 0; i < texts.size(); i++) {
                    String text = texts.get(i);
                    int index = Integer.parseInt(text.substring(text.lastIndexOf("chunk-") + "chunk-".length()));
                    vectors[i] = TestEmbeddings.unitVector(8, index);
                }
                return new EmbeddingBackend.Batch(vectors, new boolean[texts.size()]);
            };
            try (var service = TestEmbeddings.create(TestEmbeddings.properties(data, TestEmbeddings.MODEL_ID),
                    (dir, s, device, nativeCache) -> backend)) {
                service.prepareIndexing();
                var message = new MailMessage("S", null, null, null, null, null, null, null, null);
                var chunks = new ArrayList<MailChunk>();
                for (int i = 0; i < 5; i++) { chunks.add(new MailChunk(null, i, null, "chunk-" + i)); }
                var vectors = service.newIndexingRun().embed(message, chunks);
                assertThat(vectors).hasSize(5);
                for (int i = 0; i < 5; i++) {
                    assertThat(vectors.get(i)).containsExactly(TestEmbeddings.unitVector(8, i));
                    assertThat(vectors.get(i)).isNotSameAs(vectors.get((i + 1) % 5));
                }
                var sizes = backend.batches.stream().map(List::size).toList();
                assertThat(sizes).containsExactlyElementsOf(cuda ? List.of(3, 2) : List.of(2, 2, 1));
            }
        }

        // Padding and shapes: masked mean pooling ignores padding; CLS takes the first token; all normalize.
        float[][][] states = new float[2][3][2];
        long[][] mask = {{1, 1, 0}, {1, 1, 1}};
        for (int b = 0; b < 2; b++) {
            for (int t = 0; t < 3; t++) {
                states[b][t][0] = b + t + 1;
                states[b][t][1] = 2 * (b + t + 1);
            }
        }
        var pooled = OnnxEmbeddingModel.pooled(states, mask);
        assertThat(pooled.length).isEqualTo(2);
        for (float[] vector : pooled) { assertThat(norm(vector)).isCloseTo(1f, org.assertj.core.data.Offset.offset(1e-5f)); }
        assertThat(pooled[0][0] / pooled[0][1]).isCloseTo(0.5f, org.assertj.core.data.Offset.offset(1e-5f));
        var first = OnnxEmbeddingModel.first(states);
        assertThat(norm(first[1])).isCloseTo(1f, org.assertj.core.data.Offset.offset(1e-5f));
        assertThat(first[1][0] / first[1][1]).isCloseTo(0.5f, org.assertj.core.data.Offset.offset(1e-5f));
        assertThatThrownBy(() -> OnnxEmbeddingModel.normalize(new float[] {0, 0})).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> OnnxEmbeddingModel.normalize(new float[] {Float.NaN, 1})).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> OnnxEmbeddingModel.pooled(states, new long[][] {{1}})).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> OnnxEmbeddingModel.first(new float[1][0][2])).isInstanceOf(IOException.class);

        // Malformed backend vectors are rejected instead of published.
        Path badData = temp.resolve("bad");
        TestEmbeddings.install(badData);
        var bad = new TestEmbeddings.FakeBackend();
        bad.dimension = 4;
        try (var service = TestEmbeddings.create(TestEmbeddings.properties(badData, TestEmbeddings.MODEL_ID),
                (dir, s, device, nativeCache) -> bad)) {
            service.prepareIndexing();
            var message = new MailMessage("S", null, null, null, null, null, null, null, null);
            var chunks = List.of(new MailChunk(null, 0, null, "x"));
            bad.responder = texts -> new EmbeddingBackend.Batch(new float[][] {{0, 0, 0, 0}}, new boolean[] {false});
            assertThatThrownBy(() -> service.newIndexingRun().embed(message, chunks))
                    .isInstanceOf(EmbeddingFailureException.class);
            bad.responder = texts -> new EmbeddingBackend.Batch(new float[][] {{1, Float.NaN, 0, 0}}, new boolean[] {false});
            assertThatThrownBy(() -> service.newIndexingRun().embed(message, chunks))
                    .isInstanceOf(EmbeddingFailureException.class);
            bad.responder = texts -> new EmbeddingBackend.Batch(new float[][] {{1, 0, 0}}, new boolean[] {false});
            assertThatThrownBy(() -> service.newIndexingRun().embed(message, chunks))
                    .isInstanceOf(EmbeddingFailureException.class);
            bad.responder = texts -> new EmbeddingBackend.Batch(new float[0][], new boolean[0]);
            assertThatThrownBy(() -> service.newIndexingRun().embed(message, chunks))
                    .isInstanceOf(EmbeddingFailureException.class);
            bad.responder = texts -> new EmbeddingBackend.Batch(new float[][] {{1, 0, 0, 0}}, new boolean[] {false, true});
            assertThatThrownBy(() -> service.newIndexingRun().embed(message, chunks))
                    .isInstanceOf(EmbeddingFailureException.class);
        }
    }

    private static float norm(float[] vector) {
        double sum = 0;
        for (float value : vector) { sum += (double) value * value; }
        return (float) Math.sqrt(sum);
    }

    private static double cosine(float[] a, float[] b) {
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            na += (double) a[i] * a[i];
            nb += (double) b[i] * b[i];
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    @Test void checksSelectedCpuModel() throws Exception {
        String supplied = System.getenv("MAIL_MCP_TEST_EMBEDDING_MODEL_DIR");
        if (supplied == null || supplied.isBlank()) {
            supplied = System.getProperty("mail.mcp.test.embeddingModelDir");
        }
        Assumptions.assumeTrue(supplied != null && !supplied.isBlank() && Files.isDirectory(Path.of(supplied)),
                "opt-in: set MAIL_MCP_TEST_EMBEDDING_MODEL_DIR to local user2-small model files");
        Path modelDir = Path.of(supplied);
        var spec = ModelCatalog.defaultSpec();
        assertThat(spec.vectorVersion()).isEqualTo("user2-small-v1");
        assertThat(spec.maxTokens()).isEqualTo(4096);
        for (var pinned : spec.files()) {
            Path file = modelDir.resolve(pinned.localName());
            assertThat(Files.size(file)).as(pinned.localName()).isEqualTo(pinned.size());
            assertThat(ModelFiles.sha256(file)).as(pinned.localName()).isEqualTo(pinned.sha256());
        }
        // The tokenizer DLL stays loaded by the JVM on Windows, so keep its cache outside @TempDir.
        Path nativeCache = Path.of("build", "tmp", "djl-native-test");
        try (var model = OnnxEmbeddingModel.open(modelDir, spec, OnnxDevice.CPU, nativeCache)) {
            assertThat(model.cuda()).isFalse();
            assertThat(model.dimension()).isEqualTo(384);
            String query = spec.queryPrefix() + "договор поставки оборудования";
            List<String> documents = List.of(
                    spec.passagePrefix() + "Счёт и договор поставки оборудования для склада",
                    spec.passagePrefix() + "Прогноз погоды на завтра и температура воздуха",
                    spec.passagePrefix() + "Договор аренды офиса на следующий год");
            var queryVector = model.embed(List.of(query)).vectors()[0];
            var docVectors = model.embed(documents);
            assertThat(queryVector).hasSize(384);
            assertThat(norm(queryVector)).isCloseTo(1f, org.assertj.core.data.Offset.offset(1e-4f));
            for (float[] vector : docVectors.vectors()) {
                assertThat(vector).hasSize(384);
                assertThat(norm(vector)).isCloseTo(1f, org.assertj.core.data.Offset.offset(1e-4f));
            }
            double firstScore = cosine(queryVector, docVectors.vectors()[0]);
            double secondScore = cosine(queryVector, docVectors.vectors()[1]);
            double thirdScore = cosine(queryVector, docVectors.vectors()[2]);
            assertThat(firstScore).isGreaterThan(secondScore).isGreaterThan(thirdScore);
            assertThat(docVectors.truncated()).containsExactly(false, false, false);

            // A padded batch gives the same vectors as single inputs.
            var balanced = model.embed(List.of(documents.get(0), documents.get(1)));
            var single0 = model.embed(List.of(documents.get(0))).vectors()[0];
            var single1 = model.embed(List.of(documents.get(1))).vectors()[0];
            assertThat(cosine(balanced.vectors()[0], single0)).isGreaterThan(0.9999);
            assertThat(cosine(balanced.vectors()[1], single1)).isGreaterThan(0.9999);
        }
    }

    @Test void onlyPackagedModelDescriptorsCanEnableDownloads() throws Exception {
        var defaults = ModelCatalog.defaultSpec();
        assertThat(defaults.builtIn()).isTrue();
        assertThat(defaults.files()).extracting(ModelSpec.PinnedFile::localName)
                .containsExactly("model.onnx", "tokenizer.json");
        var dir = Files.createTempDirectory(temp, "local");
        try (var input = getClass().getResourceAsStream("/models/user2-small/model.json")) {
            Files.copy(input, dir.resolve("model.json"));
        }
        var local = ModelCatalog.readCustomSpec(dir, "manual");
        assertThat(local.builtIn()).isFalse();
        assertThat(local.files()).isEmpty();
        assertThat(local.repository()).isNull();
        assertThat(local.revision()).isNull();
        assertThat(local.maxTokens()).isEqualTo(defaults.maxTokens());
        assertThat(local.queryPrefix()).isEqualTo(defaults.queryPrefix());
        assertThat(local.passagePrefix()).isEqualTo(defaults.passagePrefix());
    }
}
