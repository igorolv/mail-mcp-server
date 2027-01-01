package mail.mcp.tools;

import mail.mcp.TestSettings;
import mail.mcp.config.JsonConfig;
import mail.mcp.connections.AuthKind;
import mail.mcp.connections.ConnectionDefinition;
import mail.mcp.connections.ConnectionRegistry;
import mail.mcp.connections.ConnectionType;
import mail.mcp.embedding.EmbeddingService;
import mail.mcp.embedding.TestEmbeddings;
import mail.mcp.index.MailIndex;
import mail.mcp.mime.MimeReader;
import mail.mcp.model.Address;
import mail.mcp.model.AttachmentInfo;
import mail.mcp.model.LocalFolder;
import mail.mcp.model.MailMessage;
import mail.mcp.model.MessageMeta;
import mail.mcp.model.MessageState;
import mail.mcp.redaction.SecretRedactor;
import mail.mcp.store.MessageStore;
import mail.mcp.sync.SyncService;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.store.FSDirectory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static mail.mcp.TestSettings.CHUNK_SIZE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SearchToolsTest {
    @TempDir Path dir;
    private MessageStore store;
    private SearchTools tools;
    private ConnectionRegistry registry;

    @BeforeEach void prepare() {
        var mapper = new JsonConfig().mailMcpObjectMapper();
        store = new MessageStore(dir, mapper);
        var definition = new ConnectionDefinition("local", null, ConnectionType.IMAP, AuthKind.APP_PASSWORD,
                null, null, dir, null);
        registry = new ConnectionRegistry(List.of(definition), d -> { throw new AssertionError("no source"); });
        tools = new SearchTools(registry, mapper, new SecretRedactor(false), TestSettings.disabled(), TestSettings.DEFAULTS.search());
        store.saveFolders(List.of(new LocalFolder("f1", "INBOX", "INBOX", "7"),
                new LocalFolder("f2", "Archive", "Archive", null)));
    }

    @Test void groupsChunksBeforeCopiesAndPaging() {
        var mapper = new JsonConfig().mailMcpObjectMapper();
        var otherDir = dir.resolve("other");
        var copyRegistry = new ConnectionRegistry(List.of(
                new ConnectionDefinition("local", null, ConnectionType.IMAP, AuthKind.APP_PASSWORD, null, null, dir, null),
                new ConnectionDefinition("other", null, ConnectionType.IMAP, AuthKind.APP_PASSWORD, null, null, otherDir, null)),
                d -> { throw new AssertionError("no source"); });
        var search = new SearchTools(copyRegistry, mapper, new SecretRedactor(false), TestSettings.disabled(), TestSettings.DEFAULTS.search());
        var keys = java.util.stream.IntStream.range(1, 5).mapToObj(i -> new java.util.UUID(0, i).toString()).toList();
        var message = new MailMessage("Subject", List.of(new Address(null, "user@example.com")), null, null,
                Instant.parse("2026-10-26T00:00:00Z"), "<copy>", null, null, null);
        try (var writer = MailIndex.openWriter(dir); var other = MailIndex.openWriter(otherDir)) {
            for (int i = 0; i < 4; i++) {
                var meta = new MessageMeta(keys.get(i), i < 2 ? "f1" : "f2", "INBOX", keys.get(i), i, null,
                        Instant.now(), MessageState.CONVERTED, null, null, i == 0, i != 0);
                writer.put(meta, i == 0 ? new MailMessage("Subject", message.from(), null, null, message.date(),
                        "<first>", null, null, null) : message, List.of(
                                new mail.mcp.model.MailChunk(null, 0, null, "Needle"),
                                new mail.mcp.model.MailChunk(null, 1, null, "Needle")));
            }
            other.put(new MessageMeta(keys.get(2), "f3", "INBOX", "remote", 0, null, Instant.now(), MessageState.CONVERTED, null),
                    message, mail.mcp.convert.MarkdownChunker.split(null, "Needle", CHUNK_SIZE));
            writer.commit();
            other.commit();
            var first = search.search("local", "Needle", "body", null, 0, 1);
            assertThat(first.total()).isEqualTo(2);
            assertThat(first.nextOffset()).isEqualTo(1);
            assertThat(mapper.readTree(mapper.writeValueAsString(first)).at("/hits/0").has("copies")).isFalse();
            var second = search.search("local", "Needle", "body", null, first.nextOffset(), 1);
            assertThat(second.nextOffset()).isNull();
            var hit = second.hits().getFirst();
            assertThat(hit.key()).isEqualTo(keys.get(1));
            assertThat(hit.snippetChunk()).isZero();
            assertThat(search.summarizeSenders("local", null, "Needle", "body", null, null, null, null, null)
                    .messages()).isEqualTo(first.total());
            assertThat(hit.copies()).containsExactly(new mail.mcp.api.MessageCopyInfo(keys.get(2), "f2"),
                    new mail.mcp.api.MessageCopyInfo(keys.get(3), "f2"));
            assertThat(hit.read()).isFalse();
            assertThat(hit.flagged()).isTrue();
            var json = mapper.readTree(mapper.writeValueAsString(hit));
            assertThat(json.at("/copies/0/key").asString()).isEqualTo(keys.get(2));
            assertThat(json.at("/copies/0/folder").asString()).isEqualTo("f2");
            assertThat(search.search("other", "Needle", "body", null, 0, 10).total()).isEqualTo(1);
            assertThat(search.search("other", "Needle", "body", null, 0, 10).hits().getFirst().copies()).isEmpty();
        }
        assertThat(copyRegistry.isInitialized("local")).isFalse();
        assertThat(copyRegistry.isInitialized("other")).isFalse();
    }

    @Test void attachmentSnippetIdentifiesAReadableAttachment() throws Exception {
        String key = store.newKey();
        var directory = store.createMessageDir(key);
        var eml = directory.resolve(MessageStore.MESSAGE_FILE);
        Files.writeString(eml, """
                Subject: Synthetic attachment
                MIME-Version: 1.0
                Content-Type: multipart/mixed; boundary=synthetic

                --synthetic
                Content-Type: text/plain

                Unrelated body.
                --synthetic
                Content-Type: application/pdf
                Content-Disposition: attachment; filename="report.pdf"

                Synthetic binary
                --synthetic--
                """.replace("\n", "\r\n"));
        var message = MimeReader.read(eml, directory.resolve("attachments")).message();
        String file = message.attachments().getFirst().file();
        String text = "A needle in the saved Markdown.";
        var meta = new MessageMeta(key, "f1", "INBOX", key, 0, null, Instant.now(), MessageState.CONVERTED, null);
        store.writeMeta(meta);
        var mapper = new JsonConfig().mailMcpObjectMapper();
        try (var index = MailIndex.openWriter(dir)) {
            index.put(meta, message, List.of(
                    new mail.mcp.model.MailChunk(null, 0, null, "Unrelated body."),
                    new mail.mcp.model.MailChunk(file, 0, "Intro", "Overview"),
                    new mail.mcp.model.MailChunk(file, 1, "Details", text)));
            put(index, "f1");
            index.commit();
        }
        Files.delete(eml);
        var hit = tools.search("local", "needle", "attachmentText", null, null, null).hits().getFirst();
        assertThat(hit.snippet()).contains("**needle**");
        assertThat(hit.snippetAttachmentFile()).isEqualTo(file);
        assertThat(hit.snippetAttachmentName()).isEqualTo("report.pdf");
        var mail = new MailTools(registry, new SyncService(registry,
                () -> { throw new AssertionError("no pandoc"); }, mapper, TestSettings.disabled(), TestSettings.INDEXING), mapper);
        assertThat(hit.snippetChunk()).isOne();
        var attachment = mail.getAttachment("local", hit.key(), hit.snippetAttachmentFile(), hit.snippetChunk());
        assertThat(attachment.breadcrumb()).isEqualTo(hit.breadcrumb()).isEqualTo("Details");
        assertThat(attachment.text()).isEqualTo(text);
        assertThat(attachment.path()).isEqualTo(directory.resolve("attachments").resolve(file).toAbsolutePath().toString());
        assertThat(hit.localPath()).isEqualTo(mail.getMessage("local", key, null).localPath());
        var json = mapper.readTree(mapper.writeValueAsString(hit));
        assertThat(json.path("snippetAttachmentFile").asString()).isEqualTo(file);
        assertThat(json.path("snippetAttachmentName").asString()).isEqualTo("report.pdf");
        var body = tools.search("local", "reports", "body", null, null, null).hits().getFirst();
        var bodyJson = mapper.readTree(mapper.writeValueAsString(body));
        assertThat(bodyJson.has("snippetAttachmentFile")).isFalse();
        assertThat(bodyJson.has("snippetAttachmentName")).isFalse();
    }

    @Test void searchByLabelFieldReturnsLabelledMessages() {
        String labelled = store.newKey();
        var meta = new MessageMeta(labelled, "f1", "INBOX", labelled, 0, null, Instant.now(),
                MessageState.CONVERTED, null, null, null, null, "900", List.of("Inbox", "My Project"));
        store.createMessageDir(labelled);
        store.writeMeta(meta);
        try (var index = MailIndex.openWriter(dir)) {
            index.put(meta, new MailMessage("Weekly report", List.of(new Address("Sender", "sender@example.com")),
                    null, null, Instant.parse("2026-10-26T00:00:00Z"), null, null, null, List.of()), mail.mcp.convert.MarkdownChunker.split(null, "Body text", CHUNK_SIZE));
            put(index, "f1");
            index.commit();
        }
        var hits = tools.search("local", "inbox", "label", null, null, null);
        assertThat(hits.total()).isEqualTo(1);
        assertThat(hits.hits().getFirst().labels()).containsExactly("Inbox", "My Project");
        assertThat(tools.search("local", "project", "label", null, null, null).total()).isEqualTo(1);
        assertThat(tools.search("local", "archive", "label", null, null, null).total()).isZero();
        assertThat(tools.search("local", "inbox", null, null, null, null).total())
                .as("labels are part of any").isEqualTo(1);
    }

    private String put(MailIndex index, String folder) {
        String key = store.newKey();
        store.createMessageDir(key);
        var meta = new MessageMeta(key, folder, "INBOX", key, 0, null, Instant.now(), MessageState.CONVERTED, null);
        store.writeMeta(meta);
        index.put(meta, new MailMessage("Договор поставки", List.of(new Address("Sender", "sender@example.com")),
                null, List.of(new Address("Copy", "copy@example.org")), Instant.parse("2026-10-26T00:00:00Z"),
                null, null, null, List.of(new AttachmentInfo("1__report.txt", "Report_2026.txt", "text/plain", 1, null, false, null, null))),
                mail.mcp.convert.MarkdownChunker.split(null, "Согласуем договоры. Reporting results.", CHUNK_SIZE));
        return key;
    }

    @Test void searchReturnsCardsWithLocalPath() {
        try (var index = MailIndex.openWriter(dir)) {
            String a = put(index, "f1");
            String b = put(index, "f1");
            put(index, "f2");
            index.commit();
            var first = tools.search("local", "договорами", null, "f1", null, 1);
            assertThat(first.connection()).isEqualTo("local");
            assertThat(first.query()).isEqualTo("договорами");
            assertThat(first.field()).isEqualTo("any");
            assertThat(first.folder()).isEqualTo("f1");
            assertThat(first.offset()).isZero();
            assertThat(first.total()).isEqualTo(2);
            assertThat(first.nextOffset()).isEqualTo(1);
            var hit = first.hits().getFirst();
            assertThat(hit.key()).isIn(a, b);
            assertThat(hit.folder()).isEqualTo("f1");
            assertThat(hit.date()).isEqualTo(Instant.parse("2026-10-26T00:00:00Z"));
            assertThat(hit.from()).isEqualTo("Sender <sender@example.com>");
            assertThat(hit.subject()).isEqualTo("Договор поставки");
            assertThat(hit.hasAttachments()).isTrue();
            assertThat(hit.state()).isEqualTo("converted");
            assertThat(hit.score()).isPositive().isFinite();
            assertThat(hit.snippet()).contains("**договоры**");
            assertThat(Path.of(hit.localPath())).isAbsolute().isDirectory().isEqualTo(store.messageDir(hit.key()));
            var next = tools.search("local", "договорами", null, "f1", first.nextOffset(), 1);
            assertThat(next.nextOffset()).isNull();
            assertThat(next.hits().getFirst().key()).isNotEqualTo(hit.key());
            assertThat(tools.search("local", "report", "body", null, null, null).total()).isEqualTo(3);
            assertThat(tools.search("local", "copy@example.org", "to", null, null, null).total()).isEqualTo(3);
            assertThat(tools.search("local", "2026", "attachmentName", null, null, null).total()).isEqualTo(3);
            assertThat(tools.search("local", "\"reporting договоры\"", "body", null, null, null).total()).isZero();
            assertThat(tools.search("local", "договоры absent", "body", null, null, null).total()).isZero();
        }
    }

    @Test void unknownFieldOrFolderIsRejected() {
        assertThatThrownBy(() -> tools.search("local", "word", "unknown", null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("any, subject, body, from, to, attachmentName");
        assertThatThrownBy(() -> tools.search("local", "word", null, "missing", null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Unknown folder key; use listFolders");
        assertThatThrownBy(() -> tools.search("unknown", "word", null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void blankOrTooLongQueryIsRejected() {
        for (String query : new String[] { null, "", " \n\t", "a".repeat(1_001) }) {
            assertThatThrownBy(() -> tools.search("local", query, null, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("query must be nonblank");
        }
        assertThat(tools.search("local", "a".repeat(1_000), null, null, null, null).total()).isZero();
    }

    @Test void oldIndexAsksForReindex() throws Exception {
        try (var directory = FSDirectory.open(dir.resolve("index"));
             var writer = new IndexWriter(directory, new IndexWriterConfig())) { writer.commit(); }
        assertThatThrownBy(() -> tools.search("local", "word", null, null, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The index was built by an older version; " +
                        "run 'mail-reindex <connection>' in a terminal or start a sync to rebuild it");
    }

    @Test void missingIndexReturnsEmptyPage() {
        var result = tools.search("local", "word", null, null, null, null);
        assertThat(result.total()).isZero();
        assertThat(result.hits()).isEmpty();
        assertThat(result.nextOffset()).isNull();
        assertThat(dir.resolve("index")).doesNotExist();
    }

    @Test void boundsAndPagingAreApplied() {
        assertThatThrownBy(() -> tools.search("local", "word", null, null, -1, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.search("local", "word", null, null, null, 0))
                .isInstanceOf(IllegalArgumentException.class);
        try (var index = MailIndex.openWriter(dir)) {
            for (int i = 0; i < 101; i++) { put(index, "f1"); }
            index.commit();
            assertThat(tools.search("local", "договор", null, null, null, null).hits()).hasSize(20);
            var capped = tools.search("local", "договор", null, null, null, 200);
            assertThat(capped.hits()).hasSize(100);
            assertThat(capped.nextOffset()).isEqualTo(100);
            var pastEnd = tools.search("local", "договор", null, null, Integer.MAX_VALUE, null);
            assertThat(pastEnd.total()).isEqualTo(101);
            assertThat(pastEnd.hits()).isEmpty();
            assertThat(pastEnd.nextOffset()).isNull();
        }
    }

    @Test void dateOnlyQueryRequiresAtLeastOneBound() {
        assertThatThrownBy(() -> tools.search("local", null, null, null, null, null, null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.search("local", " ".repeat(1001), null, null, null, null, "2026-10-26", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.search("local", null, "bad", null, null, null, "2026-10-26", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.search("local", null, null, "bad", null, null, "2026-10-26", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.search("local", null, null, null, null, null, "bad", null)).isInstanceOf(IllegalArgumentException.class);
        var empty = tools.search("local", " ", null, null, null, null, "2026-10-26", null);
        assertThat(empty.query()).isNull(); assertThat(empty.total()).isZero(); assertThat(empty.since()).isEqualTo(Instant.parse("2026-10-26T00:00:00Z"));
        try (var index = MailIndex.openWriter(dir)) { put(index, "f1"); put(index, "f2"); index.commit(); assertThat(tools.search("local", null, null, null, null, null, "2026-10-26", "2026-10-27").total()).isEqualTo(2); }
    }
    @Test void stopWordsWithDatesRemainAnEmptyTextSearch() {
        try (var index = MailIndex.openWriter(dir)) { put(index, "f1"); index.commit(); assertThat(tools.search("local", "the and", "body", null, null, null, "2026-10-26", null).total()).isZero(); }
    }


    @Test void textAndDateSearchExposeStoredFlags() {
        for (Boolean value : new Boolean[] {true, false, null}) {
            String key = store.newKey();
            var meta = new MessageMeta(key, "f1", "INBOX", key, 0, null, Instant.now(),
                    MessageState.CONVERTED, null, null, value, value);
            var message = new MailMessage("Flags", null, null, null, Instant.parse("2026-10-25T12:00:00Z"),
                    null, null, null, null);
            try (var writer = MailIndex.openWriter(dir)) {
                writer.put(meta, message, mail.mcp.convert.MarkdownChunker.split(null, "Needle", CHUNK_SIZE));
                writer.commit();
                for (var result : List.of(tools.search("local", "Needle", "body", null, null, null),
                        tools.search("local", null, null, null, null, null, "2026-10-25", "2026-10-26"))) {
                    var hit = result.hits().stream().filter(c -> c.key().equals(key)).findFirst().orElseThrow();
                    assertThat(hit.read()).isEqualTo(value);
                    assertThat(hit.flagged()).isEqualTo(value);
                }
            }
        }
        assertThat(registry.isInitialized("local")).isFalse();
    }

    private EmbeddingService vectorService(TestEmbeddings.FakeBackend backend, String version, int dimension,
                                           int batchSize) {
        TestEmbeddings.install(dir, TestEmbeddings.MODEL_ID, version, 4096, batchSize, batchSize);
        backend.dimension = dimension;
        return TestEmbeddings.create(TestEmbeddings.properties(dir, TestEmbeddings.MODEL_ID),
                (d, spec, device, nativeCache) -> backend);
    }

    private TestEmbeddings.FakeBackend fixedQueryBackend(int dimension, float[] queryVector) {
        var backend = new TestEmbeddings.FakeBackend();
        backend.dimension = dimension;
        backend.responder = texts -> {
            float[][] vectors = new float[texts.size()][];
            boolean[] cut = new boolean[texts.size()];
            for (int i = 0; i < texts.size(); i++) {
                vectors[i] = texts.get(i).startsWith("q: ") ? queryVector.clone()
                        : TestEmbeddings.defaultVector(texts.get(i), dimension);
            }
            return new mail.mcp.embedding.EmbeddingBackend.Batch(vectors, cut);
        };
        return backend;
    }

    private String putWithVectors(MailIndex index, String folder, String subject, String from, Instant date,
                                  String messageId, List<mail.mcp.model.MailChunk> chunks, List<float[]> vectors) {
        String key = store.newKey();
        var attachments = new java.util.ArrayList<AttachmentInfo>();
        for (var chunk : chunks) {
            if (chunk.file() != null) {
                String file = chunk.file();
                String name = file.contains("__") ? file.substring(file.indexOf("__") + 2) : file;
                boolean present = attachments.stream().anyMatch(a -> a.file().equals(file));
                if (!present) {
                    attachments.add(new AttachmentInfo(file, name, "text/plain", 1, null, false, null, null));
                }
            }
        }
        var message = new MailMessage(subject, from == null ? null : List.of(new Address(null, from)), null, null,
                date, messageId, null, null, attachments);
        var meta = new MessageMeta(key, folder, "INBOX", key, 0, null, Instant.now(), MessageState.CONVERTED, null);
        index.put(meta, message, chunks, vectors);
        return key;
    }

    private SearchTools toolsAt(Path connectionDir, EmbeddingService embeddings) {
        var mapper = new JsonConfig().mailMcpObjectMapper();
        var definition = new ConnectionDefinition("local", null, ConnectionType.IMAP, AuthKind.APP_PASSWORD,
                null, null, connectionDir, null);
        var localRegistry = new ConnectionRegistry(List.of(definition), d -> {
            throw new AssertionError("no mail source for local reads");
        });
        return new SearchTools(localRegistry, mapper, new SecretRedactor(false), embeddings, TestSettings.DEFAULTS.search());
    }

    @Test void pagesFixedVectorCandidates() throws Exception {
        var mapper = new JsonConfig().mailMcpObjectMapper();
        var backend = fixedQueryBackend(4, new float[] {1, 0, 0, 0});
        var embeddings = vectorService(backend, "test-v1", 4, 1);
        var chunks = new java.util.ArrayList<mail.mcp.model.MailChunk>();
        var vectors = new java.util.ArrayList<float[]>();
        for (int i = 0; i < 501; i++) {
            chunks.add(new mail.mcp.model.MailChunk(null, i, null, "crowded passage " + i));
            vectors.add(new float[] {1, 0, 0, 0});
        }
        String crowded;
        try (var index = MailIndex.openWriter(dir, false, "test-v1")) {
            crowded = putWithVectors(index, "f1", "Crowded", "user@example.com",
                    Instant.parse("2026-10-26T00:00:00Z"), "<crowded>", chunks, vectors);
            putWithVectors(index, "f1", "Second", "user@example.com", Instant.parse("2026-10-26T00:00:00Z"),
                    "<second>", List.of(new mail.mcp.model.MailChunk(null, 0, null, "second passage")),
                    List.of(new float[] {0.99f, 0.141067f, 0, 0}));
            index.commit();
        }
        var vectorTools = toolsAt(dir, embeddings);
        var first = vectorTools.search("local", "zzzznomatch", "body", null, 0, 1);
        assertThat(first.mode()).isEqualTo("hybrid");
        assertThat(first.totalIsExact()).isFalse();
        assertThat(first.total()).as("k=500 is requested once; a crowded owner is not paged or retried to fill")
                .isOne();
        assertThat(first.hits()).hasSize(1);
        assertThat(first.hits().getFirst().key()).isEqualTo(crowded);
        assertThat(first.nextOffset()).isNull();
        var beyond = vectorTools.search("local", "zzzznomatch", "body", null, 1, 1);
        assertThat(beyond.total()).isOne();
        assertThat(beyond.hits()).isEmpty();

        // Many owners: the hybrid list is bounded to 100 groups; lexical totals stay exact beyond 100.
        Path manyDir = dir.resolve("many");
        var manyStore = new MessageStore(manyDir, mapper);
        var manyBackend = fixedQueryBackend(4, new float[] {1, 0, 0, 0});
        var manyEmbeddings = new EmbeddingService(manyDir.resolve("model-data"), TestEmbeddings.MODEL_ID, "cpu",
                TestSettings.modelFiles(), (d, spec, device, nativeCache) -> manyBackend);
        TestEmbeddings.install(manyDir.resolve("model-data"));
        try (var index = MailIndex.openWriter(manyDir, false, "test-v1")) {
            for (int i = 0; i < 102; i++) {
                String key = manyStore.newKey();
                var meta = new MessageMeta(key, "f1", "INBOX", key, 0, null, Instant.now(),
                        MessageState.CONVERTED, null);
                index.put(meta, new MailMessage("Message " + i, List.of(new Address(null, "user@example.com")),
                                null, null, Instant.parse("2026-10-26T00:00:00Z"), "<many-" + i + ">", null, null, null),
                        List.of(new mail.mcp.model.MailChunk(null, 0, null, "needle passage " + i)),
                        List.of(new float[] {1, 0, 0, 0}));
            }
            index.commit();
        }
        var manyTools = toolsAt(manyDir, manyEmbeddings);
        var hybrid = manyTools.search("local", "needle", "body", null, 80, 30);
        assertThat(hybrid.mode()).isEqualTo("hybrid");
        assertThat(hybrid.totalIsExact()).isFalse();
        assertThat(hybrid.total()).isEqualTo(100);
        assertThat(hybrid.hits()).hasSize(20);
        assertThat(hybrid.nextOffset()).isNull();
        var hybridPage = manyTools.search("local", "needle", "body", null, 0, 100);
        assertThat(hybridPage.hits()).hasSize(100).extracting(mail.mcp.api.SearchHitInfo::key).doesNotHaveDuplicates();
        var lexical = manyTools.search("local", "needle", "body", null, 100, 20, null, null, null, "lexical");
        assertThat(lexical.mode()).isEqualTo("lexical");
        assertThat(lexical.totalIsExact()).isTrue();
        assertThat(lexical.total()).isEqualTo(102);
        assertThat(lexical.hits()).hasSize(2);
        assertThat(lexical.nextOffset()).isNull();
        var defaultMany = manyTools.search("local", "needle", "body", null, 100, 20);
        assertThat(defaultMany.mode()).isEqualTo("hybrid");
        assertThat(defaultMany.total()).isEqualTo(100);
        assertThat(defaultMany.hits()).isEmpty();
        var json = mapper.writeValueAsString(hybridPage);
        assertThat(json).contains("\"mode\":\"hybrid\"").contains("\"totalIsExact\":false")
                .doesNotContain("vectorVersion", "embedding");
        var hitJson = mapper.readTree(json).at("/hits/0");
        assertThat(hitJson.has("key")).isTrue();
        assertThat(hitJson.has("snippet")).isTrue();
        assertThat(hitJson.has("snippetChunk")).isTrue();
        assertThat(hitJson.has("copies")).isFalse();
        assertThat(hitJson.has("vector")).isFalse();
    }

    @Test void validatesModesAndOpensWinningChunk() throws Exception {
        var mapper = new JsonConfig().mailMcpObjectMapper();
        var backend = fixedQueryBackend(4, new float[] {1, 0, 0, 0});
        var embeddings = vectorService(backend, "test-v1", 4, 1);
        Instant date = Instant.parse("2026-10-26T00:00:00Z");
        String key;
        try (var index = MailIndex.openWriter(dir, false, "test-v1")) {
            String file = "1__report.txt";
            key = putWithVectors(index, "f1", "Needle subject", "sender@example.com", date, "<mode>", List.of(
                    new mail.mcp.model.MailChunk(null, 0, null, "Needle body"),
                    new mail.mcp.model.MailChunk(file, 0, "Intro", "First attachment passage"),
                    new mail.mcp.model.MailChunk(file, 1, "Appendix", "Winning semantic passage with tail")),
                    List.of(new float[] {0.2f, 0.98f, 0, 0}, new float[] {0.1f, 0.995f, 0, 0},
                            new float[] {1, 0, 0, 0}));
            index.commit();
        }
        var vectorTools = toolsAt(dir, embeddings);
        var byDefault = vectorTools.search("local", "zsemanticz", null, null, null, null);
        assertThat(byDefault.mode()).isEqualTo("hybrid");
        assertThat(byDefault.totalIsExact()).isFalse();
        var hit = byDefault.hits().getFirst();
        assertThat(hit.key()).isEqualTo(key);
        assertThat(hit.snippet()).isEqualTo("Winning semantic passage with tail").doesNotContain("**");
        assertThat(hit.snippetChunk()).isOne();
        assertThat(hit.snippetAttachmentFile()).isEqualTo("1__report.txt");
        assertThat(hit.snippetAttachmentName()).isEqualTo("report.txt");
        assertThat(hit.breadcrumb()).isEqualTo("Appendix");
        var mail = new MailTools(registry, new SyncService(registry,
                () -> { throw new AssertionError("no pandoc"); }, mapper, TestSettings.disabled(), TestSettings.INDEXING), mapper);
        var opening = mail.getAttachment("local", key, hit.snippetAttachmentFile(), hit.snippetChunk());
        assertThat(opening.text()).isEqualTo("Winning semantic passage with tail");
        assertThat(opening.breadcrumb()).isEqualTo("Appendix");
        assertThat(opening.chunk()).isEqualTo(hit.snippetChunk());

        for (String field : new String[] {null, "any", "body", "attachmentText"}) {
            assertThat(vectorTools.search("local", "needle", field, null, null, null).mode())
                    .as("default field %s", field).isEqualTo("hybrid");
        }
        for (String field : new String[] {"subject", "from", "attachmentName"}) {
            assertThat(vectorTools.search("local", "needle", field, null, null, null).mode())
                    .as("metadata field %s", field).isEqualTo("lexical");
        }
        var metadataDefault = vectorTools.search("local", "needle", "subject", null, null, null);
        assertThat(metadataDefault.totalIsExact()).isTrue();
        var dateOnly = vectorTools.search("local", null, "body", null, null, null, "2026-10-26", "2026-10-27");
        assertThat(dateOnly.mode()).isEqualTo("lexical");
        assertThat(dateOnly.totalIsExact()).isTrue();
        var fromOnly = vectorTools.search("local", null, null, null, null, null, null, null, "sender@example.com");
        assertThat(fromOnly.mode()).isEqualTo("lexical");
        var explicitLexical = vectorTools.search("local", "needle", "body", null, null, null, null, null, null, "lexical");
        assertThat(explicitLexical.mode()).isEqualTo("lexical");
        assertThat(explicitLexical.totalIsExact()).isTrue();
        assertThat(explicitLexical.hits().getFirst().snippet()).contains("**Needle**");

        // Vectors disabled: default lexical, explicit hybrid rejected.
        SearchTools lexicalTools;
        try (var disabled = TestSettings.disabled()) {
            lexicalTools = toolsAt(dir, disabled);
            assertThat(lexicalTools.search("local", "needle", null, null, null, null).mode()).isEqualTo("lexical");
            assertThatThrownBy(() -> lexicalTools.search("local", "needle", null, null, null, null, null, null, null, "hybrid"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("embedding model");
        }

        for (String bad : new String[] {"vector", "", "semantic"}) {
            assertThatThrownBy(() -> vectorTools.search("local", "needle", null, null, null, null, null, null, null, bad))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("mode must be lexical or hybrid");
        }
        assertThatThrownBy(() -> vectorTools.search("local", "needle", "subject", null, null, null, null, null, null, "hybrid"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Hybrid search supports field");
        assertThatThrownBy(() -> vectorTools.search("local", null, "body", null, null, null, "2026-10-26", null, null, "hybrid"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nonblank query");
        assertThatThrownBy(() -> vectorTools.search("local", " ", "body", null, null, null, null, null, "sender@example.com", "hybrid"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nonblank query");

        // Missing model files: explicit hybrid is actionable and never downloads or repairs.
        var missing = TestEmbeddings.create(TestEmbeddings.properties(dir, "missing-model"),
                (d, spec, device, nativeCache) -> backend);
        var missingTools = toolsAt(dir, missing);
        assertThatThrownBy(() -> missingTools.search("local", "needle", null, null, null, null, null, null, null, "hybrid"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("missing-model")
                .hasMessageContaining("model.json");
        assertThat(dir.resolve("models").resolve("missing-model")).doesNotExist();
        assertThat(registry.isInitialized("local")).isFalse();
    }

    @Test void fallsBackOnlyForImplicitHybrid() throws Exception {
        var mapper = new JsonConfig().mailMcpObjectMapper();
        for (String kind : List.of("lexical-index", "version-mismatch", "missing-files")) {
            Path connection = dir.resolve(kind);
            Path modelData = connection.resolve("model-data");
            var backend = fixedQueryBackend(4, new float[] {1, 0, 0, 0});
            EmbeddingService embeddings;
            if (kind.equals("version-mismatch")) {
                TestEmbeddings.install(modelData, TestEmbeddings.MODEL_ID, "test-v1", 4096, 1, 1);
                backend.dimension = 4;
                embeddings = TestEmbeddings.create(TestEmbeddings.properties(modelData, TestEmbeddings.MODEL_ID),
                        (d, spec, device, nativeCache) -> backend);
            } else if (kind.equals("missing-files")) {
                TestEmbeddings.install(modelData, TestEmbeddings.MODEL_ID, "test-v1", 4096, 1, 1);
                Files.delete(modelData.resolve("models").resolve(TestEmbeddings.MODEL_ID).resolve("model.onnx"));
                backend.dimension = 4;
                embeddings = TestEmbeddings.create(TestEmbeddings.properties(modelData, TestEmbeddings.MODEL_ID),
                        (d, spec, device, nativeCache) -> backend);
            } else {
                TestEmbeddings.install(modelData, TestEmbeddings.MODEL_ID, "test-v1", 4096, 1, 1);
                backend.dimension = 4;
                embeddings = TestEmbeddings.create(TestEmbeddings.properties(modelData, TestEmbeddings.MODEL_ID),
                        (d, spec, device, nativeCache) -> backend);
            }
            String version = kind.equals("lexical-index") ? null
                    : kind.equals("version-mismatch") ? "old-v1" : "test-v1";
            var localStore = new MessageStore(connection, mapper);
            try (var index = MailIndex.openWriter(connection, false, version)) {
                for (int i = 0; i < 102; i++) {
                    String key = localStore.newKey();
                    var meta = new MessageMeta(key, "f1", "INBOX", key, 0, null, Instant.now(),
                            MessageState.CONVERTED, null);
                    index.put(meta, new MailMessage("Subject " + i, List.of(new Address(null, "user@example.com")),
                                    null, null, Instant.parse("2026-10-26T00:00:00Z"), "<f-" + i + ">", null, null, null),
                            mail.mcp.convert.MarkdownChunker.split(null, "needle body " + i, CHUNK_SIZE));
                }
                index.commit();
            }
            try (embeddings) {
                var localTools = toolsAt(connection, embeddings);
                for (var page : List.of(new int[] {0, 20}, new int[] {100, 20}, new int[] {0, 100})) {
                    var implicit = localTools.search("local", "needle", "body", null, page[0], page[1]);
                    var explicit = localTools.search("local", "needle", "body", null, page[0], page[1],
                            null, null, null, "lexical");
                    assertThat(implicit.mode()).as(kind).isEqualTo("lexical");
                    assertThat(implicit.totalIsExact()).isTrue();
                    assertThat(implicit.total()).isEqualTo(102).isEqualTo(explicit.total());
                    assertThat(implicit.offset()).isEqualTo(explicit.offset());
                    assertThat(implicit.nextOffset()).isEqualTo(explicit.nextOffset());
                    assertThat(implicit.hits()).usingRecursiveComparison().isEqualTo(explicit.hits());
                }
                assertThat(backend.opens.get()).as("fallback never loads the model").isZero();
                var explicitHybrid = org.assertj.core.api.Assertions.catchThrowable(() ->
                        localTools.search("local", "needle", "body", null, null, null,
                                null, null, null, "hybrid"));
                assertThat(explicitHybrid).isInstanceOf(IllegalArgumentException.class);
                if (kind.equals("missing-files")) {
                    assertThat(explicitHybrid.getMessage()).contains("model.onnx");
                } else {
                    assertThat(explicitHybrid.getMessage()).contains("mail-reindex");
                }
            }
            if (kind.equals("missing-files")) {
                assertThat(modelData.resolve("models").resolve(TestEmbeddings.MODEL_ID).resolve("model.onnx"))
                        .doesNotExist();
                try (var files = Files.list(modelData.resolve("models").resolve(TestEmbeddings.MODEL_ID))) {
                    assertThat(files.map(path -> path.getFileName().toString())
                            .filter(name -> name.endsWith(".part"))).isEmpty();
                }
            }
        }
    }

}
