package mail.mcp.cli;

import mail.mcp.TestSettings;
import mail.mcp.config.JsonConfig;
import mail.mcp.config.MailMcpProperties;
import mail.mcp.convert.Pandoc;
import mail.mcp.convert.PandocException;
import mail.mcp.embedding.EmbeddingService;
import mail.mcp.embedding.TestEmbeddings;
import mail.mcp.index.MailIndex;
import mail.mcp.index.MailIndexReader;
import mail.mcp.index.SearchField;
import mail.mcp.model.MessageMeta;
import mail.mcp.model.MessageState;
import mail.mcp.store.MessageStore;
import mail.mcp.sync.MessageProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static mail.mcp.TestSettings.INDEXING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MailReindexCommandTest {
    @TempDir Path temp;
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();

    @Test void reprocessKeepsFailedMetadata() throws Exception {
        configuration();
        var failed = save(null);
        save("Subject: Forms\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\nНесколько писем");
        assertThat(run()).isZero();
        assertThat(new MailReprocessCommand(CliFixtures.registry(properties()), CliFixtures.MAPPER,
                () -> new Pandoc("unused"), TestSettings.disabled(), INDEXING).run(new String[] {"test"},
                new PrintStream(output, true, StandardCharsets.UTF_8))).isZero();
        try (var reader = MailIndexReader.open(temp.resolve("test")).orElseThrow()) {
            assertThat(reader.count("f1")).isEqualTo(2);
            assertThat(reader.search("писем", SearchField.BODY, null, 0, 20).total()).isOne();
        }
        assertThat(store().readMeta(failed.key())).contains(failed);
        assertThat(output()).contains("RESULT: OK (1 messages, 1 converted, 0 failed)");
    }

    private void configuration() throws Exception {
        Files.writeString(temp.resolve("connections.json"), """
                {"connections":{"test":{"type":"imap","host":"imap.example.com",
                "username":"user@example.com","password":"${TEST_CREDENTIAL}"}}}
                """);
    }

    private MailMcpProperties properties() {
        return TestSettings.properties(temp.toString(), "none", "cpu");
    }

    private int run(Supplier<Pandoc> locator, String... args) {
        return new MailReindexCommand(CliFixtures.registry(properties()), CliFixtures.MAPPER,
                locator, TestSettings.disabled(), INDEXING).run(args,
                new PrintStream(output, true, StandardCharsets.UTF_8));
    }

    private int run() { return run(() -> new Pandoc("unused"), "test"); }
    private String output() { return output.toString(StandardCharsets.UTF_8); }
    private MessageStore store() {
        return new MessageStore(temp.resolve("test"), new JsonConfig().mailMcpObjectMapper());
    }

    private MessageMeta save(String mime) throws Exception {
        var store = store();
        String key = store.newKey();
        var directory = store.createMessageDir(key);
        if (mime != null) { Files.writeString(directory.resolve(MessageStore.MESSAGE_FILE), mime); }
        var meta = new MessageMeta(key, "f1", "INBOX", key, 0, null, Instant.now(),
                mime == null ? MessageState.FAILED : MessageState.DOWNLOADED,
                mime == null ? "Synthetic failure" : null);
        store.writeMeta(meta);
        return meta;
    }

    @Test void rebuildsChunksFromOriginals() throws Exception {
        configuration();
        var converted = save("Subject: Converted header\r\nFrom: Sender <sender@example.com>\r\n"
                + "Content-Type: multipart/mixed; boundary=parts\r\n\r\n"
                + "--parts\r\nContent-Type: text/plain\r\n\r\nOriginal body\r\n"
                + "--parts\r\nContent-Type: text/plain\r\nContent-Disposition: attachment; filename=notes.txt\r\n\r\n"
                + "Original attachment\r\n--parts--\r\n");
        new MessageProcessor(store(), new Pandoc("unused"), INDEXING).process(converted);
        var directoryPath = store().messageDir(converted.key());
        var metadata = directoryPath.resolve("meta.json");
        var original = directoryPath.resolve("attachments/1__notes.txt");
        Files.writeString(original, "Local attachment");
        Files.writeString(directoryPath.resolve("attachments/1__notes.txt.md"), "Obsolete attachment");
        var savedMeta = Files.readString(metadata);
        var savedTime = Files.getLastModifiedTime(metadata);
        // Legacy sidecars are ignored and left alone.
        var bodyFile = store().messageDir(converted.key()).resolve("body.md");
        Files.writeString(bodyFile, "Preserved markdown body");
        var downloaded = save("Subject: Downloaded header\r\n\r\nDownloaded content");
        var failed = save(null);
        var failedConversion = save("Subject: Failed conversion\r\n\r\nExcluded content");
        store().writeMeta(new MessageMeta(failedConversion.key(), "f1", "INBOX", failedConversion.ref(),
                0, null, failedConversion.downloadedAt(), MessageState.FAILED, "Synthetic conversion failure"));
        String incomplete = store().newKey();
        store().createMessageDir(incomplete);
        try (var index = MailIndex.openWriter(temp.resolve("test"))) {
            index.put(converted, null, mail.mcp.convert.MarkdownChunker.split(null, "Stale data", TestSettings.CHUNK_SIZE));
            index.put(new MessageMeta(store().newKey(), "f1", "INBOX", "stale", 0, null, Instant.now(),
                    MessageState.DOWNLOADED, null), null, mail.mcp.convert.MarkdownChunker.split(null, "Stale data", TestSettings.CHUNK_SIZE));
        }
        var missing = save("Subject: Missing\r\n\r\nUnavailable");
        new MessageProcessor(store(), new Pandoc("unused"), INDEXING).process(missing);
        Files.delete(store().messageDir(missing.key()).resolve(MessageStore.MESSAGE_FILE));
        try (var directory = org.apache.lucene.store.FSDirectory.open(temp.resolve("test/index"));
             var writer = new org.apache.lucene.index.IndexWriter(directory, new org.apache.lucene.index.IndexWriterConfig())) {
            writer.setLiveCommitData(java.util.Map.of("schema", "5").entrySet());
        }
        byte[] mime = Files.readAllBytes(store().messageDir(converted.key()).resolve(MessageStore.MESSAGE_FILE));
        assertThat(run()).isZero();
        assertThat(output().lines().toList()).contains("Mail reindex (offline)", "RESULT: OK (5 messages indexed)")
                .anyMatch(line -> line.contains("original unavailable"));
        assertThat(Files.readString(metadata)).isEqualTo(savedMeta);
        assertThat(Files.getLastModifiedTime(metadata)).isEqualTo(savedTime);
        assertThat(original).hasContent("Local attachment");
        assertThat(bodyFile).hasContent("Preserved markdown body");
        assertThat(Files.readAllBytes(store().messageDir(converted.key()).resolve(MessageStore.MESSAGE_FILE))).isEqualTo(mime);
        assertThat(store().messageDir(incomplete)).doesNotExist();
        assertThat(store().readMeta(downloaded.key()).orElseThrow().state()).isEqualTo(MessageState.CONVERTED);
        assertThat(store().readMeta(failed.key())).contains(failed);
        try (var reader = MailIndexReader.open(temp.resolve("test")).orElseThrow()) {
            assertThat(reader.current()).isTrue();
            assertThat(reader.count("f1")).isEqualTo(5);
            assertThat(reader.search("converted", SearchField.SUBJECT, null, 0, 20).hits())
                    .extracting(hit -> hit.card().key()).containsExactly(converted.key());
            assertThat(reader.search("preserved", SearchField.BODY, null, 0, 20).total()).isZero();
            assertThat(reader.passage(converted.key(), "1__notes.txt", 0, 1).text()).isEqualTo("Local attachment");
            assertThat(reader.entry(missing.key()).catalog().count(null)).isZero();
            assertThat(reader.passage(converted.key(), null, 0, 1).text()).isEqualTo("Original body");
            assertThat(reader.search("downloaded", SearchField.BODY, null, 0, 20).total()).isEqualTo(1);
            assertThat(reader.search("stale", SearchField.BODY, null, 0, 20).total()).isZero();
            assertThat(reader.search("excluded", SearchField.ANY, null, 0, 20).total()).isZero();
        }
    }

    @Test void lockedIndexExitsFive() throws Exception {
        configuration();
        try (var index = MailIndex.openWriter(temp.resolve("test"))) {
            var meta = save(null);
            index.put(meta, null, java.util.List.of());
            index.commit();
            assertThat(run()).isEqualTo(5);
            assertThat(index.keys()).containsExactly(meta.key());
        }
        assertThat(output()).contains("RESULT: FAILED (Connection is being synchronized by another process)");
    }

    @Test void missingPandocStopsBeforeTheIndex() throws Exception {
        configuration();
        assertThat(run(() -> { throw new PandocException("pandoc not found on PATH"); }, "test")).isEqualTo(2);
        assertThat(output()).contains("RESULT: FAILED (pandoc not found; check PATH or mail-mcp.conversion.pandoc-executable)");
        assertThat(temp.resolve("test/index")).doesNotExist();
    }

    @Test void printsProgressEveryThousand() throws Exception {
        configuration();
        for (int i = 0; i < 1_001; i++) { save(null); }
        assertThat(run()).isZero();
        assertThat(output().lines().toList()).containsExactly("Mail reindex (offline)",
                "  1000 messages indexed", "RESULT: OK (1001 messages indexed)");
    }

    @Test void configurationAndStorageErrorsUseFixedMessages() throws Exception {
        assertThat(run(() -> { throw new AssertionError("Must not locate"); }, "--help")).isZero();
        assertThat(run(() -> new Pandoc("unused"))).isEqualTo(2);
        assertThat(run()).isEqualTo(2);
        configuration();
        assertThat(run(() -> new Pandoc("unused"), "unknown")).isEqualTo(2);
        Files.writeString(temp.resolve("connections.json"), "not JSON");
        assertThat(run()).isEqualTo(2);
        configuration();
        Files.createDirectories(temp.resolve("test"));
        Files.writeString(temp.resolve("test/index"), "SYNTHETIC_PRIVATE_VALUE");
        assertThat(run()).isEqualTo(4);
        assertThat(output()).contains("RESULT: FAILED (local storage error; details withheld)")
                .doesNotContain("SYNTHETIC_PRIVATE_VALUE");
    }

    private MailMcpProperties modelProperties(String modelId, String device) {
        return TestSettings.properties(temp.toString(), modelId, device);
    }

    private int reindex(EmbeddingService embeddings, MailMcpProperties properties) {
        return new MailReindexCommand(CliFixtures.registry(properties), CliFixtures.MAPPER,
                () -> new Pandoc("unused"), embeddings, INDEXING).run(new String[] {"test"},
                new PrintStream(output, true, StandardCharsets.UTF_8));
    }

    private Map<String, String> commitData() throws Exception {
        try (var directory = org.apache.lucene.store.FSDirectory.open(temp.resolve("test/index"));
             var reader = org.apache.lucene.index.DirectoryReader.open(directory)) {
            return reader.getIndexCommit().getUserData();
        }
    }

    private int documentCount() throws Exception {
        try (var directory = org.apache.lucene.store.FSDirectory.open(temp.resolve("test/index"));
             var reader = org.apache.lucene.index.DirectoryReader.open(directory)) {
            return reader.numDocs();
        }
    }

    @Test void requiresFullRebuildForModelChange() throws Exception {
        configuration();
        save("Subject: First\r\n\r\nAlpha body");
        save("Subject: Second\r\n\r\nBeta body");
        TestEmbeddings.install(temp, TestEmbeddings.MODEL_ID, "model-a-v1", 4096, 1, 4);
        var backendA = new TestEmbeddings.FakeBackend();
        backendA.dimension = 4;
        try (var serviceA = modelProperties(TestEmbeddings.MODEL_ID, "cpu").embeddingService(
                (dir, spec, device, nativeCache) -> backendA)) {
            assertThat(reindex(serviceA, modelProperties(TestEmbeddings.MODEL_ID, "cpu"))).isZero();
            assertThat(output().lines().toList()).contains("  Embedded 2 chunks (0 truncated)",
                    "RESULT: OK (2 messages indexed)");
            assertThat(commitData()).containsEntry("schema", MailIndex.SCHEMA)
                    .containsEntry("vectorVersion", "model-a-v1");
            int documents = documentCount();
            try (var reader = MailIndexReader.open(temp.resolve("test")).orElseThrow()) {
                assertThat(reader.vectorVersion()).isEqualTo("model-a-v1");
                assertThat(reader.search("Alpha", SearchField.BODY, null, 0, 10).total()).isOne();
            }
            try (var directory = org.apache.lucene.store.FSDirectory.open(temp.resolve("test/index"));
                 var reader = org.apache.lucene.index.DirectoryReader.open(directory)) {
                var searcher = new org.apache.lucene.search.IndexSearcher(reader);
                assertThat(searcher.count(new org.apache.lucene.search.KnnFloatVectorQuery("vector",
                        new float[] {1, 0, 0, 0}, 10))).isEqualTo(2);
            }
            // A different vector version is refused before modifying the index or signing in.
            var propertiesB = modelProperties(TestEmbeddings.MODEL_ID, "cpu");
            TestEmbeddings.install(temp, TestEmbeddings.MODEL_ID, "model-b-v1", 4096, 1, 4);
            var backendB = new TestEmbeddings.FakeBackend();
            backendB.dimension = 4;
            try (var serviceB = propertiesB.embeddingService(
                    (dir, spec, device, nativeCache) -> backendB)) {
                assertThatThrownBy(() -> MailIndex.openWriter(temp.resolve("test"), false, "model-b-v1"))
                        .isInstanceOf(MailIndex.SettingsMismatchException.class)
                        .hasMessageContaining("mail-reindex");
                assertThat(commitData()).containsEntry("vectorVersion", "model-a-v1");
                assertThat(documentCount()).isEqualTo(documents);

                int beforeSync = output.size();
                var sync = new MailSyncCommand(CliFixtures.registry(propertiesB), CliFixtures.MAPPER,
                        () -> new Pandoc("unused"), serviceB, INDEXING);
                assertThat(sync.run(new String[] {"test"},
                        new PrintStream(output, true, StandardCharsets.UTF_8))).isNotZero();
                assertThat(output.toString(StandardCharsets.UTF_8).substring(beforeSync))
                        .contains("RESULT: FAILED").contains("mail-reindex");
                assertThat(commitData()).containsEntry("vectorVersion", "model-a-v1");
                assertThat(documentCount()).isEqualTo(documents);

                int beforeReprocess = output.size();
                var reprocess = new MailReprocessCommand(CliFixtures.registry(propertiesB), CliFixtures.MAPPER,
                        () -> new Pandoc("unused"), serviceB, INDEXING);
                assertThat(reprocess.run(new String[] {"test"},
                        new PrintStream(output, true, StandardCharsets.UTF_8))).isNotZero();
                assertThat(output.toString(StandardCharsets.UTF_8).substring(beforeReprocess))
                        .contains("RESULT: FAILED").contains("mail-reindex");
                assertThat(commitData()).containsEntry("vectorVersion", "model-a-v1");
                assertThat(documentCount()).isEqualTo(documents);

                // Lexical reads stay available on the compatible schema after a mismatch.
                try (var reader = MailIndexReader.open(temp.resolve("test")).orElseThrow()) {
                    assertThat(reader.current()).isTrue();
                    assertThat(reader.search("Alpha", SearchField.BODY, null, 0, 10).total()).isOne();
                }

                // The explicit full rebuild is the only way to switch and update the commit key.
                output.reset();
                assertThat(reindex(serviceB, propertiesB)).isZero();
                assertThat(commitData()).containsEntry("vectorVersion", "model-b-v1");
                try (var reader = MailIndexReader.open(temp.resolve("test")).orElseThrow()) {
                    assertThat(reader.vectorVersion()).isEqualTo("model-b-v1");
                    assertThat(reader.search("Beta", SearchField.BODY, null, 0, 10).total()).isOne();
                }
                assertThat(output().lines().toList()).contains("  Embedded 2 chunks (0 truncated)");
            }

            // Disabling vectors requires an explicit rebuild and omits vectorVersion.
            var disabledProps = modelProperties("none", "cpu");
            try (var disabled = TestSettings.disabled()) {
                output.reset();
                assertThat(reindex(disabled, disabledProps)).isZero();
                assertThat(commitData()).doesNotContainKey("vectorVersion");
                assertThat(output()).doesNotContain("Embedded");
                try (var directory = org.apache.lucene.store.FSDirectory.open(temp.resolve("test/index"));
                     var reader = org.apache.lucene.index.DirectoryReader.open(directory)) {
                    assertThat(reader.getIndexCommit().getUserData()).containsEntry("schema", MailIndex.SCHEMA);
                }
            }
            // Re-enabling vectors on the lexical index also requires an explicit rebuild.
            output.reset();
            assertThat(reindex(serviceA, modelProperties(TestEmbeddings.MODEL_ID, "cpu"))).isZero();
            assertThat(commitData()).containsEntry("vectorVersion", "model-a-v1");
            assertThat(output()).contains("Embedded 2 chunks");
            try (var reader = MailIndexReader.open(temp.resolve("test")).orElseThrow()) {
                assertThat(reader.search("Alpha", SearchField.BODY, null, 0, 10).total()).isOne();
            }
        }
    }

    @Test void oversizedVectorsLeaveTheExistingIndexIntact() throws Exception {
        configuration();
        var original = save("Subject: First\r\n\r\nAlpha body");
        try (var index = MailIndex.openWriter(temp.resolve("test"))) {
            index.put(original, null, java.util.List.of());
            index.commit();
        }
        TestEmbeddings.install(temp);
        var properties = modelProperties(TestEmbeddings.MODEL_ID, "cpu");
        for (int declared : new int[] {1536, 0}) {
            output.reset();
            var backend = new TestEmbeddings.FakeBackend();
            backend.dimension = declared;
            backend.responder = texts -> TestEmbeddings.batch(texts, 1536, text -> false);
            try (var service = properties.embeddingService((dir, spec, device, cache) -> backend)) {
                assertThat(reindex(service, properties)).isOne();
                assertThat(backend.closes.get()).isOne();
            }
            assertThat(backend.calls.get()).isEqualTo(declared == 0 ? 1 : 0);
            assertThat(output()).contains("1536", "Lucene", "1024");
            assertThat(commitData()).doesNotContainKey("vectorVersion");
            assertThat(documentCount()).isOne();
        }
    }

    @Test void stopsOnceWhenModelCannotLoad() throws Exception {
        configuration();
        var first = save("Subject: First\r\n\r\nAlpha body");
        save("Subject: Second\r\n\r\nBeta body");
        TestEmbeddings.install(temp, TestEmbeddings.MODEL_ID, "test-v1", 4096, 1, 4);
        // Existing usable index: recreation would replace it only after the model is ready.
        try (var index = MailIndex.openWriter(temp.resolve("test"))) {
            index.put(first, null, java.util.List.of());
            index.commit();
        }
        int documents = documentCount();
        var attempts = new AtomicInteger();
        try (var broken = modelProperties(TestEmbeddings.MODEL_ID, "cpu").embeddingService(
                (dir, spec, device, nativeCache) -> {
                    attempts.incrementAndGet();
                    throw new java.io.IOException("synthetic model load failure");
                })) {
            assertThat(reindex(broken, modelProperties(TestEmbeddings.MODEL_ID, "cpu"))).isNotZero();
        }
        assertThat(attempts.get()).as("initialization is tried once, not per message").isOne();
        assertThat(output().lines().toList()).hasSize(2);
        assertThat(output()).contains("RESULT: FAILED").contains("synthetic model load failure")
                .doesNotContain("RESULT: OK", "Embedded");
        assertThat(commitData()).doesNotContainKey("vectorVersion");
        assertThat(documentCount()).isEqualTo(documents);
        try (var reader = MailIndexReader.open(temp.resolve("test")).orElseThrow()) {
            assertThat(reader.entry(first.key()).card().key()).isEqualTo(first.key());
        }
        assertThat(store().readMeta(first.key()).orElseThrow().state()).isEqualTo(MessageState.DOWNLOADED);
    }
}
