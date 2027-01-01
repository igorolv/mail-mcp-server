package mail.mcp.index;

import mail.mcp.TestSettings;
import mail.mcp.config.JsonConfig;
import mail.mcp.model.MessageMeta;
import mail.mcp.model.MessageState;
import mail.mcp.store.MessageStore;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexOptions;
import org.apache.lucene.store.FSDirectory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;

import static mail.mcp.TestSettings.CHUNK_SIZE;
import static mail.mcp.TestSettings.INDEXING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MailIndexTest {
    @TempDir Path connectionDir;

    @Test void replacesAllChunksByOwner() throws Exception {
        var meta = meta("a", "f1", "101");
        var attachment = new mail.mcp.model.AttachmentInfo("1__a", "a", "text/plain", 10, null, false, null, null);
        var message = new mail.mcp.model.MailMessage("Report", null, null, null, null, null, null, null,
                java.util.List.of(attachment));
        var chunks = new java.util.ArrayList<mail.mcp.model.MailChunk>();
        chunks.add(new mail.mcp.model.MailChunk(null, 0, null, "Body"));
        for (int i = 0; i < 15; i++) { chunks.add(new mail.mcp.model.MailChunk("1__a", i, null, "Data " + i)); }
        try (var index = MailIndex.openWriter(connectionDir);
             var directory = FSDirectory.open(connectionDir.resolve("index"))) {
            index.put(meta, message, chunks);
            index.commit();
            assertThat(index.keys()).containsExactly("a");
            try (var raw = DirectoryReader.open(directory); var reader = MailIndexReader.open(connectionDir).orElseThrow()) {
                assertThat(raw.numDocs()).isEqualTo(17);
                assertThat(reader.count("f1")).isOne();
                assertThat(reader.entry("a").catalog().count("1__a")).isEqualTo(15);
            }
            index.put(meta, message, chunks.subList(0, 2));
            index.commit();
            try (var raw = DirectoryReader.open(directory)) { assertThat(raw.numDocs()).isEqualTo(3); }
            index.delete("a");
            index.commit();
            try (var raw = DirectoryReader.open(directory)) { assertThat(raw.numDocs()).isZero(); }
        }
    }

    @Test void rejectsLegacyCustomAnalysisAndRebuildsWithStandardStems() throws Exception {
        try (var directory = FSDirectory.open(connectionDir.resolve("index"));
             var writer = new org.apache.lucene.index.IndexWriter(directory, new org.apache.lucene.index.IndexWriterConfig())) {
            writer.setLiveCommitData(Map.of("schema", MailIndex.SCHEMA, "wordForms", "old").entrySet());
        }
        try (var reader = MailIndexReader.open(connectionDir).orElseThrow()) {
            assertThat(reader.current()).isFalse();
        }
        try (var index = MailIndex.openWriter(connectionDir)) {
            index.put(meta("a", "f1", "101"), null, mail.mcp.convert.MarkdownChunker.split(null, "договоры писем", CHUNK_SIZE));
        }
        try (var directory = FSDirectory.open(connectionDir.resolve("index"));
             var reader = DirectoryReader.open(directory)) {
            assertThat(reader.getIndexCommit().getUserData())
                    .containsExactlyInAnyOrderEntriesOf(Map.of("schema", MailIndex.SCHEMA, "chunkMaxChars", Integer.toString(CHUNK_SIZE)));
        }
        try (var reader = MailIndexReader.open(connectionDir).orElseThrow()) {
            assertThat(reader.current()).isTrue();
            assertThat(reader.search("договор", SearchField.BODY, null, 0, 10).total()).isOne();
            assertThat(reader.search("письмо", SearchField.BODY, null, 0, 10).total()).isZero();
        }
    }

    private MessageStore store() {
        return new MessageStore(connectionDir, new JsonConfig().mailMcpObjectMapper());
    }

    private static MessageMeta meta(String key, String folderKey, String ref) {
        return new MessageMeta(key, folderKey, "INBOX", ref, 12, "a".repeat(64),
                Instant.parse("2026-10-25T12:00:00Z"), MessageState.DOWNLOADED, null);
    }

    @Test void labelSearchMatchesLabelWordsAndCardsCarryLabels() {
        var labelled = new MessageMeta("a", "f1", "INBOX", "101", 12, "a".repeat(64),
                Instant.parse("2026-10-25T12:00:00Z"), MessageState.CONVERTED, null, null, null, null,
                "900", java.util.List.of("Inbox", "My Project"));
        try (var index = MailIndex.openWriter(connectionDir)) {
            index.put(labelled, null, mail.mcp.convert.MarkdownChunker.split(null, "Body text", CHUNK_SIZE));
            index.put(meta("b", "f1", "102"), null, mail.mcp.convert.MarkdownChunker.split(null, "Body text", CHUNK_SIZE));
            index.commit();
            assertThat(index.keysByStableId("900")).containsExactly("a");
        }
        try (var reader = MailIndexReader.open(connectionDir).orElseThrow()) {
            assertThat(reader.search("Inbox", SearchField.LABEL, null, 0, 20).hits())
                    .extracting(hit -> hit.card().key()).containsExactly("a");
            assertThat(reader.search("project", SearchField.LABEL, null, 0, 20).total()).isEqualTo(1);
            assertThat(reader.search("INBOX", SearchField.ANY, null, 0, 20).total()).isEqualTo(1);
            assertThat(reader.search("Archive", SearchField.LABEL, null, 0, 20).total()).isZero();
            var cards = reader.cards("f1", 0, 10);
            assertThat(cards).filteredOn(card -> card.key().equals("a")).singleElement()
                    .extracting(card -> card.labels()).isEqualTo(java.util.List.of("Inbox", "My Project"));
            assertThat(cards).filteredOn(card -> card.key().equals("b")).singleElement()
                    .extracting(card -> card.labels()).isNull();
        }
    }

    private static void save(MessageStore store, MessageMeta meta) {
        store.createMessageDir(meta.key());
        store.writeMeta(meta);
    }

    @Test void oldSchemaIsRecreatedOnOpen() throws Exception {
        try (var directory = FSDirectory.open(connectionDir.resolve("index"));
             var writer = new org.apache.lucene.index.IndexWriter(directory, new org.apache.lucene.index.IndexWriterConfig())) {
            var doc = new org.apache.lucene.document.Document();
            doc.add(new org.apache.lucene.document.StringField("key", "old", org.apache.lucene.document.Field.Store.YES));
            writer.addDocument(doc);
            writer.setLiveCommitData(Map.of("schema", "2").entrySet());
            writer.commit();
        }
        try (var index = MailIndex.openWriter(connectionDir)) { assertThat(index.keys()).isEmpty(); }
        try (var reader = MailIndexReader.open(connectionDir).orElseThrow()) { assertThat(reader.current()).isTrue(); }
        try (var directory = FSDirectory.open(connectionDir.resolve("index"));
             var reader = DirectoryReader.open(directory)) {
            assertThat(reader.getIndexCommit().getUserData().get("schema")).isEqualTo("6");
        }
    }

    @Test void recreateFlagEmptiesTheIndex() {
        try (var index = MailIndex.openWriter(connectionDir)) { index.put(meta("a", "f1", "101"), null, java.util.List.of()); }
        try (var index = MailIndex.openWriter(connectionDir, true)) { assertThat(index.keys()).isEmpty(); }
        try (var reader = MailIndexReader.open(connectionDir).orElseThrow()) { assertThat(reader.current()).isTrue(); }
    }

    @Test void addressIsAnExactTerm() {
        var message = new mail.mcp.model.MailMessage("Subject",
                java.util.List.of(new mail.mcp.model.Address("Name", "ivan.testov@example.com")),
                null, null, null, null, null, null, null);
        try (var index = MailIndex.openWriter(connectionDir)) { index.put(meta("a", "f1", "101"), message, java.util.List.of()); }
        try (var reader = MailIndexReader.open(connectionDir).orElseThrow()) {
            assertThat(reader.search("IVAN.TESTOV@EXAMPLE.COM", SearchField.FROM, null, 0, 20).total()).isEqualTo(1);
            assertThat(reader.search("ivan.testov", SearchField.FROM, null, 0, 20).total()).isZero();
            assertThat(reader.search("example.com", SearchField.FROM, null, 0, 20).total()).isZero();
            assertThat(reader.search("Name", SearchField.FROM, null, 0, 20).hits().getFirst().snippet()).isNull();
        }
    }

    @Test void putReplacesByKeyAndDeleteRemoves() {
        var store = store();
        String key = store.newKey();
        try (var index = MailIndex.openWriter(connectionDir)) {
            assertThat(index.keys()).isEmpty();
            assertThat(index.folderRefs("f1")).isEmpty();
            index.put(meta(key, "f1", "101"), null, java.util.List.of());
            assertThat(index.keys()).containsExactly(key);
            assertThat(index.folderRefs("f1")).containsExactlyEntriesOf(Map.of("101", key));
            index.put(meta(key, "f2", "102"), null, java.util.List.of());
            assertThat(index.keys()).containsExactly(key);
            assertThat(index.folderRefs("f1")).isEmpty();
            assertThat(index.folderRefs("f2")).containsExactlyEntriesOf(Map.of("102", key));
            index.delete(key);
            assertThat(index.keys()).isEmpty();
            assertThat(index.folderRefs("f2")).isEmpty();
        }
    }

    @Test void folderRefsReturnOnlyThatFolder() {
        var store = store();
        String a = store.newKey();
        String b = store.newKey();
        String c = store.newKey();
        try (var index = MailIndex.openWriter(connectionDir)) {
            index.put(meta(a, "f1", "101"), null, java.util.List.of());
            index.put(meta(b, "f10", "102"), null, java.util.List.of());
            index.put(meta(c, "f1", "AAMk/x+y="), null, java.util.List.of());
            assertThat(index.folderRefs("f1")).containsExactlyInAnyOrderEntriesOf(
                    Map.of("101", a, "AAMk/x+y=", c));
            assertThat(index.folderRefs("f10")).containsExactlyEntriesOf(Map.of("102", b));
            assertThat(index.folderRefs("f2")).isEmpty();
        }
    }

    @Test void committedDocumentsSurviveReopen() throws IOException {
        String a = store().newKey();
        String b = store().newKey();
        try (var index = MailIndex.openWriter(connectionDir)) {
            index.put(meta(a, "f1", "101"), null, java.util.List.of());
            index.commit();
            index.put(meta(b, "f1", "102"), null, java.util.List.of());
        }
        try (var index = MailIndex.openWriter(connectionDir)) {
            assertThat(index.keys()).containsExactlyInAnyOrder(a, b);
            assertThat(index.folderRefs("f1")).containsExactlyInAnyOrderEntriesOf(Map.of("101", a, "102", b));
        }
        try (var directory = FSDirectory.open(connectionDir.resolve("index"));
             var reader = DirectoryReader.open(directory)) {
            var document = reader.storedFields().document(0);
            assertThat(document.getFields()).extracting(field -> field.name())
                    .containsExactlyInAnyOrder("owner", "catalog", "key", "ref", "folder", "state");
            assertThat(document.get("folder")).isEqualTo("INBOX");
            assertThat(document.get("state")).isEqualTo("downloaded");
        }
    }

    @Test void secondWriterOnTheSameConnectionIsRefused() {
        try (var first = MailIndex.openWriter(connectionDir)) {
            assertThatThrownBy(() -> MailIndex.openWriter(connectionDir))
                    .isInstanceOf(IndexLockedException.class)
                    .hasMessage("Connection is being synchronized by another process").hasNoCause();
            assertThat(first.keys()).isEmpty();
        }
        try (var next = MailIndex.openWriter(connectionDir)) {
            assertThat(next.keys()).isEmpty();
        }
    }

    @Test void reconcileDeletesIncompleteDirectoriesAndIndexesMissingOnes() throws IOException {
        var store = store();
        var a = meta(store.newKey(), "f1", "101");
        String b = store.newKey();
        String c = store.newKey();
        var alreadyIndexed = meta(store.newKey(), "f2", "104");
        save(store, a);
        store.createMessageDir(b);
        save(store, alreadyIndexed);
        try (var index = MailIndex.openWriter(connectionDir)) {
            index.put(meta(c, "f1", "103"), null, java.util.List.of());
            index.put(alreadyIndexed, null, java.util.List.of());
            // Matching indexed identities need no restoration; metadata is checked for reassignment.
            var missingKeys = index.reconcile(store);
            assertThat(missingKeys).containsExactly(a.key());
            assertThat(index.keys()).containsExactly(alreadyIndexed.key());
            for (String missing : missingKeys) { index.put(store.readMeta(missing).orElseThrow(), null, java.util.List.of()); }
            index.commit();
            assertThat(index.keys()).containsExactlyInAnyOrder(a.key(), alreadyIndexed.key());
            assertThat(index.folderRefs("f1")).containsExactlyEntriesOf(Map.of("101", a.key()));
            assertThat(store.messageDir(b)).doesNotExist();
            assertThat(store.keys()).containsExactlyInAnyOrder(a.key(), alreadyIndexed.key());
        }
        try (var directory = FSDirectory.open(connectionDir.resolve("index"));
             var reader = DirectoryReader.open(directory)) {
            assertThat(reader.numDocs()).isEqualTo(2);
        }
    }

    @Test void reconcileRepairsRefChangedInMetadata() throws IOException {
        var store = store();
        String key = store.newKey();
        var old = new MessageMeta(key, "f1", "INBOX", "101", 12, "a".repeat(64),
                Instant.parse("2026-10-25T12:00:00Z"), MessageState.CONVERTED, null);
        save(store, old);
        Files.writeString(store.messageDir(key).resolve(MessageStore.MESSAGE_FILE), "Subject: Saved\r\n\r\nOriginal body");
        Files.writeString(store.messageDir(key).resolve("body.md"), "Saved Markdown");
        try (var index = MailIndex.openWriter(connectionDir)) {
            var p = new mail.mcp.sync.MessageProcessor(store, new mail.mcp.convert.Pandoc("unused"), INDEXING).load(old);
            index.put(old, p.message(), p.chunks());
        }
        var moved = new MessageMeta(key, "f2", "Archive", "new/ref", old.size(), old.sha256(), old.downloadedAt(),
                old.state(), null);
        store.writeMeta(moved);
        try (var index = MailIndex.openWriter(connectionDir)) {
            assertThat(index.reconcile(store)).containsExactly(key);
            mail.mcp.sync.SyncRunner.restore(store, index,
                    new mail.mcp.sync.MessageProcessor(store, new mail.mcp.convert.Pandoc("unused"), INDEXING));
            assertThat(index.folderRefs("f1")).isEmpty();
            assertThat(index.folderRefs("f2")).containsEntry("new/ref", key);
            assertThat(index.reconcile(store)).isEmpty();
        }
        try (var reader = MailIndexReader.open(connectionDir).orElseThrow()) {
            assertThat(reader.passage(key, null, 0, 1).text()).isEqualTo("Original body");
            assertThat(reader.entry(key).card().subject()).isEqualTo("Saved");
            assertThat(reader.entry(key).folder()).isEqualTo("Archive");
        }
        assertThat(Files.readString(store.messageDir(key).resolve("body.md"))).isEqualTo("Saved Markdown");
    }

    @Test void deletedIndexIsRestoredFromDisk() throws IOException {
        var store = store();
        var a = meta(store.newKey(), "f1", "101");
        var b = meta(store.newKey(), "f1", "AAMk/x+y=");
        var c = meta(store.newKey(), "f2", "103");
        Set<String> keys;
        Map<String, String> f1;
        Map<String, String> f2;
        try (var index = MailIndex.openWriter(connectionDir)) {
            for (var meta : new MessageMeta[] { a, b, c }) {
                save(store, meta);
                index.put(meta, null, java.util.List.of());
            }
            keys = index.keys();
            f1 = index.folderRefs("f1");
            f2 = index.folderRefs("f2");
        }
        Path indexDir = connectionDir.resolve("index");
        assertThat(indexDir.toAbsolutePath().normalize().getParent())
                .isEqualTo(connectionDir.toAbsolutePath().normalize());
        try (var paths = Files.walk(indexDir)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) { Files.delete(path); }
        }
        assertThat(indexDir).doesNotExist();
        try (var index = MailIndex.openWriter(connectionDir)) {
            assertThat(index.keys()).isEmpty();
            for (String missing : index.reconcile(store)) { index.put(store.readMeta(missing).orElseThrow(), null, java.util.List.of()); }
            index.commit();
            assertThat(index.keys()).isEqualTo(keys);
            assertThat(index.folderRefs("f1")).isEqualTo(f1);
            assertThat(index.folderRefs("f2")).isEqualTo(f2);
        }
    }

    @Test void failedMessageWithoutMimeIsIndexed() throws IOException {
        var store = store();
        String key = store.newKey();
        var meta = new MessageMeta(key, "f1", "INBOX", "101", 0, null,
                Instant.parse("2026-10-25T12:00:00Z"), MessageState.FAILED, "Synthetic download failure");
        save(store, meta);
        try (var index = MailIndex.openWriter(connectionDir)) {
            for (String missing : index.reconcile(store)) { index.put(store.readMeta(missing).orElseThrow(), null, java.util.List.of()); }
            index.commit();
            assertThat(index.keys()).containsExactly(key);
            assertThat(index.folderRefs("f1")).containsExactlyEntriesOf(Map.of("101", key));
            assertThat(store.messageDir(key)).isDirectory();
            assertThat(store.messageDir(key).resolve(MessageStore.MESSAGE_FILE)).doesNotExist();
        }
        try (var directory = FSDirectory.open(connectionDir.resolve("index"));
             var reader = DirectoryReader.open(directory)) {
            var document = reader.storedFields().document(0);
            assertThat(document.getFields()).extracting(field -> field.name())
                    .containsExactlyInAnyOrder("owner", "catalog", "key", "ref", "folder", "state", "error");
            assertThat(document.get("state")).isEqualTo("failed");
            assertThat(document.get("error")).isEqualTo(meta.error());
            assertThat(reader.leaves().getFirst().reader().getFieldInfos().fieldInfo("error").getIndexOptions())
                    .isEqualTo(IndexOptions.NONE);
        }
    }

    @Test void movesPreserveVectors() throws Exception {
        String a = store().newKey();
        String b = store().newKey();
        var date = Instant.parse("2026-10-25T12:00:00Z");
        var messageA = new mail.mcp.model.MailMessage("A", null, null, null, date, null, null, null, null);
        var messageB = new mail.mcp.model.MailMessage("B", null, null, null, date, null, null, null,
                java.util.List.of(new mail.mcp.model.AttachmentInfo("1__file", "file.txt", "text/plain", 1,
                        null, false, null, null)));
        try (var index = MailIndex.openWriter(connectionDir, false, "test-v1")) {
            index.put(meta(a, "f1", "101"), messageA,
                    java.util.List.of(new mail.mcp.model.MailChunk(null, 0, null, "Alpha")),
                    java.util.List.of(new float[] {1, 0, 0, 0}));
            index.put(meta(b, "f1", "102"), messageB,
                    java.util.List.of(new mail.mcp.model.MailChunk(null, 0, null, "Beta"),
                            new mail.mcp.model.MailChunk("1__file", 0, null, "Gamma")),
                    java.util.List.of(new float[] {0, 1, 0, 0}, new float[] {0, 0, 1, 0}));
            index.commit();
        }
        var moved = new MessageMeta(a, "f2", "Archive", "new/ref", 12, "a".repeat(64),
                date, MessageState.CONVERTED, null);
        try (var index = MailIndex.openWriter(connectionDir, false, "test-v1")) {
            index.updateMetadata(moved);
            index.commit();
        }
        try (var directory = FSDirectory.open(connectionDir.resolve("index"));
             var reader = org.apache.lucene.index.DirectoryReader.open(directory)) {
            assertThat(reader.getIndexCommit().getUserData()).containsEntry("vectorVersion", "test-v1");
            var searcher = new org.apache.lucene.search.IndexSearcher(reader);
            assertThat(searcher.count(new org.apache.lucene.search.TermQuery(
                    new org.apache.lucene.index.Term("type", "CHUNK")))).isEqualTo(3);
            var nearA = searcher.search(new org.apache.lucene.search.KnnFloatVectorQuery("vector",
                    new float[] {1, 0, 0, 0}, 10), 10);
            assertThat(nearA.scoreDocs).hasSize(3);
            var owners = java.util.Arrays.stream(nearA.scoreDocs)
                    .map(hit -> {
                        try { return reader.storedFields().document(hit.doc).get("owner"); }
                        catch (IOException e) { throw new java.io.UncheckedIOException(e); }
                    }).toList();
            assertThat(owners).contains(a, b);
            var inArchive = searcher.search(new org.apache.lucene.search.KnnFloatVectorQuery("vector",
                    new float[] {1, 0, 0, 0}, 10,
                    org.apache.lucene.document.NumericDocValuesField.newSlowExactQuery("chunkFolder", 2L)), 10);
            assertThat(inArchive.scoreDocs).hasSize(1);
            assertThat(reader.storedFields().document(inArchive.scoreDocs[0].doc).get("owner")).isEqualTo(a);
            var chunksByOwner = searcher.count(new org.apache.lucene.search.TermQuery(
                    new org.apache.lucene.index.Term("owner", b)));
            assertThat(chunksByOwner).isEqualTo(3); // MESSAGE + two CHUNK documents
        }
        try (var index = MailIndex.openWriter(connectionDir, false, "test-v1")) {
            index.delete(b);
            index.commit();
        }
        try (var directory = FSDirectory.open(connectionDir.resolve("index"));
             var reader = org.apache.lucene.index.DirectoryReader.open(directory)) {
            assertThat(reader.numDocs()).isEqualTo(2);
            var searcher = new org.apache.lucene.search.IndexSearcher(reader);
            assertThat(searcher.count(new org.apache.lucene.search.TermQuery(
                    new org.apache.lucene.index.Term("type", "CHUNK")))).isOne();
            assertThat(searcher.count(new org.apache.lucene.search.TermQuery(
                    new org.apache.lucene.index.Term("owner", b)))).isZero();
            var all = searcher.search(new org.apache.lucene.search.KnnFloatVectorQuery("vector",
                    new float[] {0, 0, 1, 0}, 10), 10);
            assertThat(all.scoreDocs).allSatisfy(hit -> {
                try {
                    assertThat(reader.storedFields().document(hit.doc).get("owner")).isEqualTo(a);
                } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
            });
        }
    }

    @Test void headersBodyAndDateUseTheSpecifiedFields() throws Exception {
        var meta = meta(store().newKey(), "f1", "101");
        var date = Instant.parse("2026-10-25T12:00:00Z");
        var message = new mail.mcp.model.MailMessage("Header subject",
                java.util.List.of(new mail.mcp.model.Address("Name", "sender@example.com"),
                        new mail.mcp.model.Address(null, "other@example.com")),
                java.util.List.of(new mail.mcp.model.Address(null, "reader@example.org")),
                java.util.List.of(new mail.mcp.model.Address("Copy", "copy@example.com")), date,
                "<message@example.com>", "<parent@example.com>",
                java.util.List.of("<one@example.com>", "<two@example.com>"),
                java.util.List.of(new mail.mcp.model.AttachmentInfo("1__part", null, "application/octet-stream", 1, null, false, null, null),
                        new mail.mcp.model.AttachmentInfo("2__file.txt", "file.txt", "text/plain", 1, null, false, null, null)));
        try (var index = MailIndex.openWriter(connectionDir)) {
            index.put(meta, message, mail.mcp.convert.MarkdownChunker.split(null, "Indexed body", CHUNK_SIZE));
            index.commit();
        }
        try (var directory = FSDirectory.open(connectionDir.resolve("index"));
             var reader = DirectoryReader.open(directory)) {
            var searcher = new org.apache.lucene.search.IndexSearcher(reader);
            var hit = searcher.search(org.apache.lucene.document.LongPoint.newExactQuery("date", date.toEpochMilli()), 1);
            assertThat(hit.totalHits.value()).isEqualTo(2);
            var document = reader.storedFields().document(hit.scoreDocs[0].doc);
            assertThat(document.getField("date").numericValue().longValue()).isEqualTo(date.toEpochMilli());
            var values = reader.leaves().getFirst().reader().getNumericDocValues("date");
            assertThat(values.advanceExact(0)).isTrue();
            assertThat(values.longValue()).isEqualTo(date.toEpochMilli());
            assertThat(document.get("subject")).isEqualTo("Header subject");
            assertThat(document.get("from")).isEqualTo("Name <sender@example.com>, other@example.com");
            assertThat(document.get("to")).isEqualTo("reader@example.org");
            assertThat(document.get("cc")).isEqualTo("Copy <copy@example.com>");
            assertThat(document.get("messageId")).isEqualTo(message.messageId());
            assertThat(document.get("inReplyTo")).isEqualTo(message.inReplyTo());
            assertThat(document.getValues("references")).containsExactlyElementsOf(message.references());
            assertThat(document.get("body")).isNull();
            assertThat(reader.storedFields().document(1).get("body")).isEqualTo("Indexed body");
            assertThat(document.get("attachmentNames")).isEqualTo("1__part\nfile.txt");
            assertThat(searcher.count(new org.apache.lucene.search.TermQuery(
                    new org.apache.lucene.index.Term("body", "indexed")))).isEqualTo(1);
        }
    }

    @Test void rebuildAndReconciliationPreserveAndRepairFlags() throws Exception {
        var store = store();
        String key = store.newKey();
        var meta = new MessageMeta(key, "f1", "INBOX", "101", 12, "a".repeat(64),
                Instant.parse("2026-10-25T12:00:00Z"), MessageState.CONVERTED, null, null, true, false);
        save(store, meta);
        Files.writeString(store.messageDir(key).resolve(MessageStore.MESSAGE_FILE), "Subject: Saved\r\n\r\nOriginal body");
        Files.writeString(store.messageDir(key).resolve("body.md"), "Saved Markdown");
        // A schema-3 commit must rebuild automatically without source access.
        try (var directory = FSDirectory.open(connectionDir.resolve("index"));
             var writer = new org.apache.lucene.index.IndexWriter(directory, new org.apache.lucene.index.IndexWriterConfig())) {
            writer.setLiveCommitData(Map.of("schema", "3").entrySet());
        }
        var processor = new mail.mcp.sync.MessageProcessor(store, new mail.mcp.convert.Pandoc("unused"), INDEXING);
        String unknownKey = store.newKey();
        var unknown = new MessageMeta(unknownKey, "f1", "INBOX", "102", 0, null, meta.downloadedAt(),
                MessageState.FAILED, "Synthetic failure");
        save(store, unknown);
        try (var index = MailIndex.openWriter(connectionDir)) {
            assertThat(index.keys()).isEmpty();
            mail.mcp.sync.SyncRunner.restore(store, index, processor);
        }
        try (var reader = MailIndexReader.open(connectionDir).orElseThrow()) {
            var cards = reader.cards("f1", 0, 10);
            var card = cards.stream().filter(c -> c.key().equals(key)).findFirst().orElseThrow();
            assertThat(card.read()).isTrue(); assertThat(card.flagged()).isFalse();
            var old = cards.stream().filter(c -> c.key().equals(unknownKey)).findFirst().orElseThrow();
            assertThat(old.read()).isNull(); assertThat(old.flagged()).isNull();
        }
        // Simulate an interrupted atomic metadata write before the index document was updated.
        var updated = new MessageMeta(key, "f1", "INBOX", "101", meta.size(), meta.sha256(), meta.downloadedAt(),
                meta.state(), null, null, false, true);
        store.writeMeta(updated);
        try (var index = MailIndex.openWriter(connectionDir)) {
            assertThat(index.reconcile(store)).containsExactly(key);
            mail.mcp.sync.SyncRunner.restore(store, index, processor);
            assertThat(index.reconcile(store)).isEmpty();
        }
        try (var directory = FSDirectory.open(connectionDir.resolve("index")); var reader = DirectoryReader.open(directory)) {
            var searcher = new org.apache.lucene.search.IndexSearcher(reader);
            var hit = searcher.search(new org.apache.lucene.search.TermQuery(new org.apache.lucene.index.Term("key", key)), 1);
            var document = reader.storedFields().document(hit.scoreDocs[0].doc);
            assertThat(document.get("read")).isEqualTo("false");
            assertThat(document.get("flagged")).isEqualTo("true");
            assertThat(document.get("body")).isNull();
            assertThat(searcher.count(new org.apache.lucene.search.TermQuery(new org.apache.lucene.index.Term("read", "false")))).isEqualTo(1);
        }
        try (var index = MailIndex.openWriter(connectionDir, true)) { mail.mcp.sync.SyncRunner.restore(store, index, processor); }
        try (var reader = MailIndexReader.open(connectionDir).orElseThrow()) {
            var card = reader.cards("f1", 0, 10).stream().filter(c -> c.key().equals(key)).findFirst().orElseThrow();
            assertThat(card.read()).isFalse(); assertThat(card.flagged()).isTrue();
        }
        assertThat(store.readMeta(key)).contains(updated);
        assertThat(Files.readString(store.messageDir(key).resolve("body.md"))).isEqualTo("Saved Markdown");
    }

    @Test void changingChunkSizeRequiresAnExplicitRebuildEvenWithoutVectors() {
        try (var index = MailIndex.openWriter(connectionDir)) {
            index.put(meta("a", "f1", "101"), null, java.util.List.of());
            index.commit();
        }
        MailIndex.requireCompatible(connectionDir, null, CHUNK_SIZE);
        assertThatThrownBy(() -> MailIndex.requireCompatible(connectionDir, null, 512))
                .isInstanceOf(MailIndex.SettingsMismatchException.class).hasMessageContaining("mail-reindex");
        assertThatThrownBy(() -> MailIndex.openWriter(connectionDir, false, null, 512))
                .isInstanceOf(MailIndex.SettingsMismatchException.class);
        try (var original = MailIndex.openWriter(connectionDir)) {
            assertThat(original.keys()).containsExactly("a");
        }
        try (var rebuilt = MailIndex.openWriter(connectionDir, true, null, 512)) {
            rebuilt.commit();
        }
        MailIndex.requireCompatible(connectionDir, null, 512);
        assertThatThrownBy(() -> MailIndex.openWriter(connectionDir))
                .isInstanceOf(MailIndex.SettingsMismatchException.class);
    }
}
