package mail.mcp.tools;

import mail.mcp.TestSettings;
import mail.mcp.config.JsonConfig;
import mail.mcp.connections.AuthKind;
import mail.mcp.connections.ConnectionDefinition;
import mail.mcp.connections.ConnectionRegistry;
import mail.mcp.connections.ConnectionType;
import mail.mcp.convert.Pandoc;
import mail.mcp.index.MailIndex;
import mail.mcp.model.LocalFolder;
import mail.mcp.model.MessageMeta;
import mail.mcp.model.MessageState;
import mail.mcp.store.MessageStore;
import mail.mcp.sync.MessageProcessor;
import mail.mcp.sync.SyncService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static mail.mcp.TestSettings.INDEXING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MailToolsTest {
    @TempDir Path dir;
    private MessageStore store;
    private MailTools tools;
    private List<String> keys;

    @BeforeEach void prepare() throws Exception {
        var mapper = new JsonConfig().mailMcpObjectMapper();
        store = new MessageStore(dir, mapper);
        var definition = new ConnectionDefinition("local", null, ConnectionType.IMAP, AuthKind.APP_PASSWORD,
                null, null, dir, null);
        var registry = new ConnectionRegistry(List.of(definition), d -> { throw new AssertionError("no source"); });
        var service = new SyncService(registry, () -> { throw new AssertionError("no pandoc"); }, mapper, TestSettings.disabled(), INDEXING);
        tools = new MailTools(registry, service, mapper);
        store.saveFolders(List.of(new LocalFolder("f1", "INBOX", "INBOX", "7"),
                new LocalFolder("f2", "Archive", "Archive", null)));
        try (var index = MailIndex.openWriter(dir)) {
            for (String fixture : List.of("M01-rfc2231-continuations.eml", "M16-unsafe-filenames.eml")) {
                String key = store.newKey();
                Files.copy(Path.of("testdata/mime", fixture), store.createMessageDir(key).resolve(MessageStore.MESSAGE_FILE));
                var meta = new MessageMeta(key, "f1", "INBOX", fixture, 0, null, Instant.now(), MessageState.DOWNLOADED, null);
                store.writeMeta(meta);
                var processed = new MessageProcessor(store, new Pandoc("unused"), INDEXING).process(meta);
                assertThat(processed.meta().state()).isEqualTo(MessageState.CONVERTED);
                index.put(processed.meta(), processed.message(), processed.chunks());
            }
            index.commit();
        }
        keys = store.keys();
    }

    @Test void getMessageReturnsStoredLabels() {
        String key = keys.getFirst();
        var meta = store.readMeta(key).orElseThrow();
        store.writeMeta(new MessageMeta(meta.key(), meta.folderKey(), meta.folder(), meta.ref(), meta.size(), meta.sha256(),
                meta.downloadedAt(), meta.state(), meta.error(), meta.fingerprint(), meta.read(), meta.flagged(),
                "900", List.of("Inbox", "Sent")));
        try (var index = MailIndex.openWriter(dir)) { index.updateMetadata(store.readMeta(key).orElseThrow()); }
        assertThat(tools.getMessage("local", key, null).labels()).containsExactly("Inbox", "Sent");
        assertThat(tools.getMessage("local", keys.get(1), null).labels()).isNull();
    }

    @Test void oldIndexIsRejectedConsistentlyAcrossMailTools() throws Exception {
        String key = keys.getFirst();
        try (var directory = org.apache.lucene.store.FSDirectory.open(dir.resolve("index"));
             var writer = new org.apache.lucene.index.IndexWriter(directory, new org.apache.lucene.index.IndexWriterConfig())) {
            writer.setLiveCommitData(java.util.Map.of("schema", "5").entrySet());
            writer.commit();
        }
        String expected = "The index was built by an older version; run 'mail-reindex local' in a terminal or start a sync to rebuild it";
        assertThatThrownBy(() -> tools.listFolders("local")).isInstanceOf(IllegalStateException.class).hasMessage(expected);
        assertThatThrownBy(() -> tools.listMessages("local", "f1", null, null)).isInstanceOf(IllegalStateException.class).hasMessage(expected);
        assertThatThrownBy(() -> tools.getMessage("local", key, null)).isInstanceOf(IllegalStateException.class).hasMessage(expected);
        assertThatThrownBy(() -> tools.getAttachment("local", key, "1__part", null)).isInstanceOf(IllegalStateException.class).hasMessage(expected);
    }

    @Test void readsChunksAndPreservesOriginalPaths() throws Exception {
        String key = keys.getFirst();
        var meta = store.readMeta(key).orElseThrow();
        var message = new MessageProcessor(store, new Pandoc("unused"), INDEXING).load(meta).message();
        String file = message.attachments().getFirst().file();
        String expected = "Attachment text 😀 конец ".repeat(1700);
        var chunks = new java.util.ArrayList<>(mail.mcp.convert.MarkdownChunker.split(null, expected, TestSettings.CHUNK_SIZE));
        chunks.addAll(mail.mcp.convert.MarkdownChunker.split(file, expected, TestSettings.CHUNK_SIZE));
        try (var index = MailIndex.openWriter(dir)) { index.put(meta, message, chunks); }
        var body = new StringBuilder();
        var text = new StringBuilder();
        Integer n = null;
        do {
            var result = tools.getMessage("local", key, n);
            var ref = result.attachments().getFirst();
            assertThat(Path.of(result.localPath())).isEqualTo(store.messageDir(key));
            assertThat(Path.of(ref.path())).isRegularFile();
            var part = tools.getAttachment("local", key, file, n);
            assertThat(part.path()).isEqualTo(ref.path());
            assertThat(part.name()).isEqualTo(ref.name());
            assertThat(part.size()).isEqualTo(ref.size());
            assertThat(part.contentType()).isEqualTo(ref.contentType());
            assertThat(part.chunk()).isEqualTo(result.chunk()).isEqualTo(n == null ? 0 : n);
            assertThat(part.totalChunks()).isEqualTo(ref.totalChunks()).isEqualTo(result.totalChunks()).isGreaterThan(1);
            body.append(result.body());
            text.append(part.text());
            n = result.nextChunk();
            assertThat(part.nextChunk()).isEqualTo(n);
        } while (n != null);
        assertThat(body.toString()).isEqualTo(expected);
        assertThat(text.toString()).isEqualTo(expected);
        Files.delete(store.messageDir(key).resolve("attachments").resolve(file));
        assertThat(tools.getAttachment("local", key, file, 1).path()).isNull();
        assertThat(tools.getAttachment("local", key, file, 1).text()).isNotBlank();
        try (var index = MailIndex.openWriter(dir)) { index.put(meta, message, List.of()); }
        var empty = tools.getMessage("local", key, 0);
        assertThat(empty.totalChunks()).isZero();
        assertThat(empty.nextChunk()).isNull();
        assertThat(empty.body()).isNull();
        var absent = tools.getAttachment("local", key, file, 0);
        assertThat(absent.totalChunks()).isZero();
        assertThat(absent.text()).isNull();
        assertThat(absent.nextChunk()).isNull();
        for (int bad : List.of(-1, 1, Integer.MAX_VALUE)) {
            assertThatThrownBy(() -> tools.getMessage("local", key, bad)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> tools.getAttachment("local", key, file, bad)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void getAttachmentRejectsUnknownFile() {
        String key = keys.getFirst();
        var ownFiles = tools.getMessage("local", key, null).attachments().stream().map(a -> a.file()).toList();
        String other = tools.getMessage("local", keys.getLast(), null).attachments().stream()
                .map(a -> a.file()).filter(file -> !ownFiles.contains(file)).findFirst().orElseThrow();
        for (String file : List.of("missing", "..\\..\\x", other)) {
            assertThatThrownBy(() -> tools.getAttachment("local", key, file, null))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> tools.getAttachment("local", key, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private void publish(mail.mcp.sync.Processed p) {
        try (var index = MailIndex.openWriter(dir)) { index.put(p.meta(), p.message(), p.chunks()); }
    }

    private String archiveMessage() throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(bytes)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("folder/entry.txt"));
            zip.write("Archive needle text".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        String key = keys.getFirst();
        Files.writeString(store.messageDir(key).resolve(MessageStore.MESSAGE_FILE),
                "Content-Type: application/zip\r\nContent-Disposition: attachment; filename=archive.zip\r\n"
                        + "Content-Transfer-Encoding: base64\r\n\r\n"
                        + java.util.Base64.getEncoder().encodeToString(bytes.toByteArray()));
        publish(new MessageProcessor(store, new Pandoc("unused"), INDEXING).process(store.readMeta(key).orElseThrow()));
        return key;
    }

    @Test void getMessageShowsArchiveEntriesWithParent() throws Exception {
        String key = archiveMessage();
        var result = tools.getMessage("local", key, null);
        assertThat(result.attachments()).extracting(a -> a.file()).containsExactly("1__archive.zip", "2__entry.txt");
        assertThat(result.attachments().getFirst().parent()).isNull();
        var entry = result.attachments().getLast();
        assertThat(entry.parent()).isEqualTo("1__archive.zip");
        assertThat(entry.name()).isEqualTo("folder/entry.txt");
        assertThat(Path.of(entry.path())).isRegularFile();
        assertThat(entry.totalChunks()).isOne();
        var mapper = new JsonConfig().mailMcpObjectMapper();
        assertThat(mapper.writeValueAsString(entry)).contains("\"parent\":\"1__archive.zip\"");
        assertThat(mapper.writeValueAsString(result.attachments().getFirst())).doesNotContain("\"parent\"");
        Files.delete(Path.of(entry.path()));
        entry = tools.getMessage("local", key, null).attachments().getLast();
        assertThat(entry.parent()).isEqualTo("1__archive.zip");
        assertThat(entry.path()).isNull();
        assertThat(store.messageDir(key).resolve("attachments/2__entry.txt")).doesNotExist();
    }

    @Test void getAttachmentReadsArchiveEntry() throws Exception {
        String key = archiveMessage();
        var entry = tools.getMessage("local", key, null).attachments().getLast();
        var result = tools.getAttachment("local", key, entry.file(), 0);
        assertThat(result.file()).isEqualTo("2__entry.txt");
        assertThat(result.name()).isEqualTo("folder/entry.txt");
        assertThat(result.path()).isEqualTo(entry.path());
        assertThat(result.text()).isEqualTo("Archive needle text");
        assertThat(result.nextChunk()).isNull();
        assertThatThrownBy(() -> tools.getAttachment("local", key, "folder/entry.txt", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void getMessageAndAttachmentExposeOutlookEntries() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(mail.mcp.convert.PandocTest.pandocAvailable());
        for (String id : new String[]{"M09", "M10"}) {
            String key = keys.getFirst();
            var directory = store.messageDir(key);
            Files.copy(mail.mcp.OutlookFixtures.fixture(id), directory.resolve(MessageStore.MESSAGE_FILE),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            var processed = new MessageProcessor(store, new Pandoc("pandoc"), INDEXING).process(store.readMeta(key).orElseThrow());
            publish(processed);
            var result = tools.getMessage("local", key, null);
            assertThat(result.attachments()).hasSize(id.equals("M09") ? 4 : 2);
            for (int i = 0; i < result.attachments().size(); i++) {
                var entry = result.attachments().get(i);
                var expected = processed.message().attachments().get(i);
                assertThat(entry.file()).isEqualTo(expected.file());
                assertThat(entry.parent()).isEqualTo(expected.parent());
                var actual = tools.getAttachment("local", key, entry.file(), null);
                assertThat(actual.path()).isEqualTo(entry.path());
                assertThat(Files.size(Path.of(actual.path()))).isEqualTo(expected.size());
                assertThat(actual.totalChunks()).isEqualTo(entry.totalChunks());
            }
            var child = result.attachments().getLast();
            assertThat(child.parent()).isEqualTo(id.equals("M09") ? "3__package.zip" : "1__winmail.dat");
            if (id.equals("M10")) {
                assertThat(child.name()).isEqualTo("Длинное имя вложения для учебного письма.txt");
                assertThat(tools.getAttachment("local", key, child.file(), null).text()).isNotBlank();
            }
        }
    }

    @Test void getAttachmentExposesLegacyOfficeText() throws Exception {
        String key = keys.getFirst();
        var directory = store.messageDir(key);
        Files.write(directory.resolve(MessageStore.MESSAGE_FILE), mail.mcp.LegacyOfficeFixtures.message());
        publish(new MessageProcessor(store, new Pandoc("unused"), INDEXING).process(store.readMeta(key).orElseThrow()));
        var message = tools.getMessage("local", key, null);
        assertThat(message.state()).isEqualTo("converted");
        assertThat(message.attachments()).hasSize(4);
        for (var entry : message.attachments().subList(0, 3)) {
            var result = tools.getAttachment("local", key, entry.file(), null);
            assertThat(result.file()).isEqualTo(entry.file());
            assertThat(result.path()).isEqualTo(entry.path());
            assertThat(result.text()).isNotBlank();
        }
        assertThat(tools.getAttachment("local", key, "4__broken.doc", null).text()).isNull();
    }

    @Test void listFoldersCountsMessagesAndShowsSynced() {
        var result = tools.listFolders("local");
        assertThat(result.folders()).extracting(f -> f.key()).containsExactly("f1", "f2");
        assertThat(result.folders().getFirst().messages()).isEqualTo(2);
        assertThat(result.folders().getFirst().synced()).isTrue();
        assertThat(result.folders().getLast().messages()).isZero();
        assertThat(result.folders().getLast().synced()).isFalse();
    }

    @Test void listMessagesPagesWithNextOffset() {
        var first = tools.listMessages("local", "f1", null, 1);
        assertThat(first.total()).isEqualTo(2);
        assertThat(first.offset()).isZero();
        assertThat(first.nextOffset()).isEqualTo(1);
        assertThat(first.messages()).hasSize(1);
        assertThat(Path.of(first.messages().getFirst().localPath())).isAbsolute().isDirectory();
        var second = tools.listMessages("local", "f1", first.nextOffset(), 1);
        assertThat(second.nextOffset()).isNull();
        assertThat(second.messages()).hasSize(1);
        assertThat(second.messages().getFirst().key()).isNotEqualTo(first.messages().getFirst().key());
        assertThat(tools.listMessages("local", "f1", Integer.MAX_VALUE, null).messages()).isEmpty();
    }

    @Test void unknownFolderKeyIsRejected() {
        assertThatThrownBy(() -> tools.listMessages("local", "missing", null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unknown folder");
    }

    @Test void listLimitIsCapped() throws Exception {
        try (var index = MailIndex.openWriter(dir)) {
            for (int i = 0; i < 201; i++) {
                index.put(new MessageMeta(store.newKey(), "f1", "INBOX", "extra" + i, 0, null,
                        Instant.now(), MessageState.FAILED, "synthetic"), null, java.util.List.of());
            }
            index.commit();
        }
        assertThat(tools.listMessages("local", "f1", null, 1000).messages()).hasSize(200);
        assertThat(tools.listMessages("local", "f1", null, null).messages()).hasSize(50);
        assertThatThrownBy(() -> tools.listMessages("local", "f1", -1, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.listMessages("local", "f1", 0, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void getMessageListsAttachmentPaths() {
        for (String key : keys) {
            var message = tools.getMessage("local", key, null);
            assertThat(message.subject()).isNotBlank();
            assertThat(message.from()).isNotEmpty();
            assertThat(message.attachments()).isNotEmpty().allSatisfy(a -> {
                assertThat(Path.of(a.path())).isRegularFile();
                assertThat(Path.of(a.path()).startsWith(Path.of(message.localPath()))).isTrue();
            });
        }
    }

    @Test void invalidOrUnknownKeyIsRejected() {
        for (String key : List.of("..\\..\\x", store.newKey())) {
            assertThatThrownBy(() -> tools.getMessage("local", key, null)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void missingOrInvalidMimeStillReturnsMetadataAndBody() throws Exception {
        String key = keys.getFirst();
        var directory = store.messageDir(key);
        String body = tools.getMessage("local", key, 0).body();
        Files.writeString(directory.resolve(MessageStore.MESSAGE_FILE),
                "Content-Type: text/plain; charset=not-a-charset\r\n\r\nBody");
        var invalid = tools.getMessage("local", key, null);
        assertThat(invalid.subject()).isNotNull();
        assertThat(invalid.body()).isEqualTo(body);
        assertThat(invalid.state()).isEqualTo("converted");
        Files.delete(directory.resolve(MessageStore.MESSAGE_FILE));
        var absent = tools.getMessage("local", key, null);
        assertThat(absent.body()).isEqualTo(body);
        assertThat(absent.totalChunks()).isOne();
        assertThat(absent.nextChunk()).isNull();
    }

    @Test void missingAttachmentHasNoPath() throws Exception {
        String key = keys.getFirst();
        var first = tools.getMessage("local", key, null).attachments().getFirst();
        Files.delete(Path.of(first.path()));
        assertThat(tools.getMessage("local", key, null).attachments().getFirst().path()).isNull();
    }

    @Test void listMessagesDateBoundsPreserveUnfilteredBehavior() throws Exception {
        var all = tools.listMessages("local", "f1", null, null); assertThat(all.total()).isEqualTo(2); assertThat(all.since()).isNull();
        assertThat(tools.listMessages("local", "f2", null, null, "2026-10-26", null).total()).isZero();
        assertThat(tools.listMessages("local", "f1", Integer.MAX_VALUE, 1, "1900-01-01", "2100-01-01").messages()).isEmpty();
        assertThatThrownBy(() -> tools.listMessages("local", "f1", null, null, "bad", null)).isInstanceOf(IllegalArgumentException.class);
        try (var paths = Files.walk(dir.resolve("index"))) {
            for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) { Files.delete(path); }
        }
        assertThat(tools.listMessages("local", "f1", null, null, "2026-10-26", null).total()).isZero();
        Files.createDirectory(dir.resolve("index"));
        try (var d = org.apache.lucene.store.FSDirectory.open(dir.resolve("index")); var w = new org.apache.lucene.index.IndexWriter(d, new org.apache.lucene.index.IndexWriterConfig().setOpenMode(org.apache.lucene.index.IndexWriterConfig.OpenMode.CREATE))) { w.commit(); }
        assertThatThrownBy(() -> tools.listMessages("local", "f1", null, null, "2026-10-26", null)).isInstanceOf(IllegalStateException.class);
    }


    @Test void messageAndListExposeTrueFalseAndUnknownFlags() throws Exception {
        String key = keys.getFirst();
        var original = store.readMeta(key).orElseThrow();
        for (Boolean value : new Boolean[] {true, false, null}) {
            var meta = new MessageMeta(key, original.folderKey(), original.folder(), original.ref(), original.size(),
                    original.sha256(), original.downloadedAt(), original.state(), original.error(), original.fingerprint(), value, value);
            store.writeMeta(meta);
            try (var index = MailIndex.openWriter(dir)) {
                var loaded = new MessageProcessor(store, new Pandoc("unused"), INDEXING).load(meta);
                index.put(meta, loaded.message(), loaded.chunks());
                index.commit();
                var card = tools.listMessages("local", "f1", null, null).messages().stream()
                        .filter(c -> c.key().equals(key)).findFirst().orElseThrow();
                assertThat(card.read()).isEqualTo(value);
                assertThat(card.flagged()).isEqualTo(value);
                // Reads stay on the last committed snapshot.
                store.writeMeta(new MessageMeta(key, "f1", "INBOX", meta.ref(), 0, null, meta.downloadedAt(),
                        MessageState.FAILED, "Synthetic failure", null, value, value));
                Files.writeString(store.messageDir(key).resolve(MessageStore.MESSAGE_FILE),
                        "Content-Type: multipart/mixed; boundary=missing\r\n\r\nnot a multipart");
                var result = tools.getMessage("local", key, null);
                assertThat(result.state()).isEqualTo("converted");
                assertThat(result.read()).isEqualTo(value);
                assertThat(result.flagged()).isEqualTo(value);
            }
        }
    }

}
